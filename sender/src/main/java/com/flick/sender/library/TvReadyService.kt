package com.flick.sender.library

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.flick.sender.FlickApplication
import com.flick.sender.MainActivity
import com.flick.sender.R
import com.flick.sender.ServerStateHolder
import com.flick.sender.net.PairingStore
import com.flick.sender.util.FlickLog
import com.flick.sender.util.IncidentJournal
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.net.Inet4Address
import java.net.InetAddress

/**
 * Contract §8: the ready window. A `connectedDevice` foreground service whose only job is to
 * keep this process — and with it the library socket — out of the cached state Android 14+
 * freezes ten seconds in, so the TV can still browse and pick right after a film.
 *
 * In ready mode (§8, §13) it also runs the doorbell: a listener on the Wi-Fi address only,
 * bound while a Wi-Fi network is up. Idle, it holds no wake lock, no Wi-Fi lock, no
 * multicast lock and no timer. A partial wake lock is only ever taken for seconds: for an
 * admitted connection until it is handled, after a valid knock, while a TV request is answered,
 * and while a listener that failed is put back.
 *
 * Ready mode stays up through a cast, beside the cast's own service: that one is not sticky,
 * so after a process death mid-film only this one brings the doorbell back. Its notification
 * has no Stop while a cast is served ([ReadyNotificationPolicy]).
 */
class TvReadyService : Service() {

    private var ready = false
    private var device: String? = null
    private var doorbell: TvDoorbell? = null
    private var networkCallback: DoorbellNetworks? = null
    private val main by lazy { Handler(Looper.getMainLooper()) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            null -> {
                // A sticky restart after the process was killed: only ready mode is sticky.
                val device = coordinator()?.readyServiceRestarted()
                if (device == null) {
                    stopSelfResult(startId)
                    return START_NOT_STICKY
                }
                promote(device, readyMode = true, startId)
            }
            ACTION_START -> {
                val device = intent.getStringExtra(EXTRA_TV)?.takeIf { it.isNotBlank() }
                    ?: getString(R.string.notif_device_generic)
                promote(device, intent.getBooleanExtra(EXTRA_READY, false), startId)
            }
            ACTION_USER_STOP -> {
                if (!ReadyNotificationPolicy.honoursStop(castServing())) {
                    FlickLog.i("library", "ready window stop ignored reason=cast")
                    IncidentJournal.record("ready_window", "state" to "stop_ignored", "reason" to "cast")
                    refreshNotification()
                } else {
                    events.tryEmit(End.USER)
                    endService(startId)
                }
            }
            // Asked of a running service only; one this command itself created holds nothing.
            ACTION_REFRESH -> if (device == null) stopSelfResult(startId) else refreshNotification()
            ACTION_REEVALUATE -> when {
                device == null -> stopSelfResult(startId)
                ready -> startDoorbell()
            }
            else -> endService(startId)
        }
        return if (ready) START_STICKY else START_NOT_STICKY
    }

    private fun promote(device: String, readyMode: Boolean, startId: Int) {
        createChannels()
        try {
            ServiceCompat.startForeground(
                this,
                NOTIF_ID,
                notification(device, readyMode),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } catch (e: RuntimeException) {
            // A start the platform let through and then refused at promotion: the window
            // simply does not open.
            FlickLog.w("library", "ready window refused err=${e.javaClass.simpleName}")
            IncidentJournal.record("ready_window", "state" to "promote_refused", "error" to e.javaClass.simpleName)
            events.tryEmit(End.REFUSED)
            endService(startId)
            return
        }
        this.device = device
        ready = readyMode
        running = readyMode
        if (readyMode) startDoorbell() else stopDoorbell()
    }

    /** The notification again, for the cast state now: no Stop while a cast is served. */
    private fun refreshNotification() {
        val name = device ?: return
        runCatching { getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, notification(name, ready)) }
            .onFailure { FlickLog.w("library", "ready notification refresh failed err=${it.javaClass.simpleName}") }
    }

    private fun castServing() = ReadyNotificationPolicy.castServing(ServerStateHolder.state.value.status)

    private fun endService(startId: Int) {
        device = null
        ready = false
        running = false
        stopDoorbell()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelfResult(startId)
    }

    override fun onDestroy() {
        running = false
        stopDoorbell()
        releaseKnockWake()
        super.onDestroy()
    }

    // --- Doorbell (contract §13) ---------------------------------------------

    private fun startDoorbell() {
        networkCallback?.let {
            it.reevaluate()
            return
        }
        val connectivity = getSystemService(ConnectivityManager::class.java) ?: return
        val store = PairingStore(this)
        // Assigned before the network watch is registered, and nothing binds before that.
        lateinit var callback: DoorbellNetworks
        val bell = TvDoorbell(
            keyFor = { tvId, keyId -> store.get(tvId)?.takeIf { it.keyId == keyId && !it.needsRepair }?.key },
            onKnock = { tvId, keyId, peerHost, reply ->
                acquireKnockWake(this@TvReadyService)
                main.post { coordinator()?.onDoorbellKnock(tvId, keyId, peerHost, reply) ?: releaseKnockWake() }
            },
            nowMs = { SystemClock.elapsedRealtime() },
            onAdmitted = { holdConnectionWake(this@TvReadyService) },
            replyFor = { tvId, _ -> coordinator()?.knockReply(tvId) ?: KnockReply.CONNECT },
            onAcceptFailed = { broken ->
                // The listener's own pauses do not count down while the phone sleeps.
                holdBriefWake(this@TvReadyService)
                if (broken) callback.listenerBroken()
            },
        )
        doorbell = bell
        callback = DoorbellNetworks(bell, store)
        // Without INTERNET: a home LAN with its uplink down is still where the TV is.
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        try {
            connectivity.registerNetworkCallback(request, callback, callback.handler)
            networkCallback = callback
        } catch (e: RuntimeException) {
            FlickLog.w("doorbell", "network watch refused err=${e.javaClass.simpleName}")
            callback.release()
            bell.shutdown()
            doorbell = null
        }
    }

    /**
     * Every Wi-Fi network up now, so losing the bound one (or its address) moves the listener
     * to another rather than leaving nothing listening: Android 12+ brings the next network up
     * before the old one goes, and a phone can hold two.
     *
     * The subnet rule is asked again whenever the pairings change, so a TV paired, moved or
     * forgotten on this network is followed without waiting for the next Wi-Fi change. All of
     * it runs on one thread of its own, off the main thread the socket binds would block.
     *
     * A bind that failed and a listener that stopped accepting are bound again by
     * [DoorbellRebindBackoff]; its waits are on the uptime clock, so only the short ones, taken
     * under the brief wake lock, are sure to run while the phone is asleep.
     */
    private inner class DoorbellNetworks(
        private val bell: TvDoorbell,
        private val store: PairingStore,
    ) : ConnectivityManager.NetworkCallback() {
        private val thread = HandlerThread("flick-doorbell-net").apply { start() }
        val handler = Handler(thread.looper)
        private val links = LinkedHashMap<Network, LinkProperties>()
        private var bound: DoorbellBinding.Choice<Network>? = null
        private var boundAtMs = 0L
        private var attempted: DoorbellBinding.Choice<Network>? = null
        private val backoff = DoorbellRebindBackoff()
        @Volatile private var released = false
        private val rebindTask = Runnable { rebind() }

        // Held here: SharedPreferences keeps its change listeners only weakly.
        private val pairingsWatch = store.watch { reevaluate() }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            links[network] = linkProperties
            rebind()
        }

        override fun onLost(network: Network) {
            links.remove(network)
            rebind()
        }

        /** From any thread; a burst of pairing writes asks once. */
        fun reevaluate() {
            handler.removeCallbacks(rebindTask)
            handler.post(rebindTask)
        }

        fun release() {
            released = true
            store.unwatch(pairingsWatch)
            thread.quitSafely()
        }

        /** From the listener thread: its socket stopped accepting and has closed itself. */
        fun listenerBroken() {
            if (released) return
            handler.post {
                // A bind since then has already replaced the listener this was about.
                if (bound == null || bell.port != null) return@post
                bound = null
                report(bell, null)
                retryIn(backoff.afterBroken(SystemClock.elapsedRealtime() - boundAtMs))
            }
        }

        private fun retryIn(waitMs: Long) {
            if (released) return
            if (waitMs <= BRIEF_WAKE_MS / 2) holdBriefWake(this@TvReadyService)
            handler.removeCallbacks(rebindTask)
            handler.postDelayed(rebindTask, waitMs)
        }

        private fun rebind() {
            val paired = store.verifiedHosts()
            val candidates = links.mapValuesTo(LinkedHashMap<Network, String?>()) { (_, properties) ->
                val addresses = properties.linkAddresses
                    .filter { it.address is Inet4Address }
                    .mapNotNull { link -> link.address.hostAddress?.let { DoorbellBinding.Address(it, link.prefixLength) } }
                DoorbellBinding.listenAddress(addresses, paired)
            }
            val next = DoorbellBinding.choose(bound, candidates)
            if (!released) onTvNetwork = next != null
            if (next != attempted) {
                attempted = next
                backoff.reset()
            }
            if (next == bound) return
            handler.removeCallbacks(rebindTask)
            if (next == null) {
                bound = null
                bell.close()
                report(bell, null)
                return
            }
            val port = runCatching { bell.bind(InetAddress.getByName(next.host)) }.getOrNull()
            // Not remembered as bound, so any network or pairing change tries again before the wait is up.
            bound = next.takeIf { port != null }
            if (port == null) retryIn(backoff.afterFailedBind()) else boundAtMs = SystemClock.elapsedRealtime()
            report(bell, port)
        }
    }

    private fun stopDoorbell() {
        val callback = networkCallback ?: return
        networkCallback = null
        onTvNetwork = false
        runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(callback) }
        callback.release()
        doorbell?.shutdown()
        doorbell = null
        coordinator()?.onDoorbellPort(null)
    }

    /** From the callback thread; a report from a listener this service has since replaced is dropped. */
    private fun report(bell: TvDoorbell, port: Int?) {
        main.post { if (doorbell === bell) coordinator()?.onDoorbellPort(port) }
    }

    private fun coordinator() = (application as? FlickApplication)?.coordinator

    private fun notification(device: String, readyMode: Boolean): Notification {
        val open = PendingIntent.getActivity(
            this,
            REQ_OPEN,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            pendingFlags(),
        )
        val stop = PendingIntent.getService(
            this,
            REQ_STOP,
            Intent(this, TvReadyService::class.java).setAction(ACTION_USER_STOP),
            pendingFlags(),
        )
        val builder = NotificationCompat.Builder(this, if (readyMode) QUIET_CHANNEL_ID else CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(getString(R.string.tv_ready_title, device))
            .setContentText(getString(if (readyMode) R.string.tv_ready_wake_text else R.string.tv_ready_text))
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        if (ReadyNotificationPolicy.showsStop(castServing())) {
            builder.addAction(
                androidx.media3.session.R.drawable.media3_icon_stop,
                getString(R.string.notif_action_stop),
                stop,
            )
        }
        return builder.build()
    }

    private fun createChannels() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.tv_ready_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.tv_ready_channel_desc)
                setShowBadge(false)
            },
        )
        // Its own id, so the person can minimise or hide just this one. LOW is the floor: the
        // system raises a foreground service's channel below LOW to LOW unless the person set it.
        manager.createNotificationChannel(
            NotificationChannel(
                QUIET_CHANNEL_ID,
                getString(R.string.tv_ready_quiet_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.tv_ready_quiet_channel_desc)
                setShowBadge(false)
            },
        )
        ConnectPrompt.createChannel(this)
    }

    /** How the service ended from inside. */
    internal enum class End { USER, REFUSED }

    companion object {
        private const val CHANNEL_ID = "tv_ready"
        private const val QUIET_CHANNEL_ID = "tv_ready_quiet"
        private const val NOTIF_ID = 43
        private const val REQ_OPEN = 11
        private const val REQ_STOP = 12
        private const val ACTION_START = "com.flick.sender.action.TV_READY_START"
        private const val ACTION_STOP = "com.flick.sender.action.TV_READY_STOP"
        private const val ACTION_USER_STOP = "com.flick.sender.action.TV_READY_USER_STOP"
        private const val ACTION_REFRESH = "com.flick.sender.action.TV_READY_REFRESH"
        private const val ACTION_REEVALUATE = "com.flick.sender.action.TV_READY_REEVALUATE"
        private const val EXTRA_TV = "com.flick.sender.extra.TV_NAME"
        private const val EXTRA_READY = "com.flick.sender.extra.TV_READY_MODE"
        private const val WAKE_TAG = "Flick:knock"
        private const val BRIEF_WAKE_TAG = "Flick:tv"
        private const val CONNECTION_WAKE_TAG = "Flick:knockConn"
        internal const val CONNECTION_WAKE_MS = KnockProtocol.DEADLINE_MS + 500L
        internal const val KNOCK_WAKE_MS = 20_000L
        internal const val BRIEF_WAKE_MS = 10_000L

        private val events = MutableSharedFlow<End>(extraBufferCapacity = 4)

        /** This process holds the service promoted in ready mode, doorbell and all. */
        @Volatile internal var running = false
            private set

        /** The doorbell has a Wi-Fi network shared with a paired TV to listen on. */
        @Volatile internal var onTvNetwork = false
            private set

        /** The window ended from inside the service: the person pressed Stop, or promotion was refused. */
        internal val ended: SharedFlow<End> = events.asSharedFlow()

        private val wakeGuard = Any()
        private var knockWake: PowerManager.WakeLock? = null

        /**
         * Held for at most [KNOCK_WAKE_MS] while a knock, or the prompt's Connect, brings the
         * library back; [releaseKnockWake] lets it go sooner.
         */
        internal fun acquireKnockWake(context: Context) {
            synchronized(wakeGuard) {
                // The application's: the lock outlives any Service instance.
                val lock = knockWake ?: context.applicationContext.getSystemService(PowerManager::class.java)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_TAG)
                    ?.apply { setReferenceCounted(false) }
                    ?: return
                knockWake = lock
                lock.acquire(KNOCK_WAKE_MS)
            }
        }

        /** The knock has been answered: the TV has a catalog, or there was nothing to dial. */
        internal fun releaseKnockWake() {
            synchronized(wakeGuard) {
                knockWake?.takeIf { it.isHeld }?.let { runCatching { it.release() } }
            }
        }

        /**
         * A fresh [KNOCK_WAKE_MS] for the work a knock began, and only while that knock's lock
         * is still held: a knock already answered, or given up on, is not woken for again.
         */
        internal fun extendKnockWake() {
            synchronized(wakeGuard) {
                knockWake?.takeIf { it.isHeld }?.let { runCatching { it.acquire(KNOCK_WAKE_MS) } }
            }
        }

        private var briefWake: PowerManager.WakeLock? = null

        /**
         * [BRIEF_WAKE_MS] of processor for work the TV is waiting on: answering a request it
         * sent, or putting the doorbell's listener back. A packet from the TV wakes a sleeping
         * phone only long enough to be received; without this the answer can sit half-built
         * until something else wakes the phone. Never released early: it is the same few
         * seconds whichever caller asked last.
         */
        internal fun holdBriefWake(context: Context) {
            synchronized(wakeGuard) {
                val lock = briefWake ?: context.applicationContext.getSystemService(PowerManager::class.java)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, BRIEF_WAKE_TAG)
                    ?.apply { setReferenceCounted(false) }
                    ?: return
                briefWake = lock
                runCatching { lock.acquire(BRIEF_WAKE_MS) }
            }
        }

        /**
         * Processor for one admitted doorbell connection, at most [KnockProtocol.DEADLINE_MS] and a
         * little over, let go by the returned call when that connection is done. Its own lock
         * per connection, so a LAN scanner or another phone's knock costs only its own seconds;
         * a valid knock has taken [acquireKnockWake] before this is let go.
         */
        internal fun holdConnectionWake(context: Context): () -> Unit {
            val lock = context.applicationContext.getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, CONNECTION_WAKE_TAG)
                ?.apply { setReferenceCounted(false) }
                ?: return {}
            if (runCatching { lock.acquire(CONNECTION_WAKE_MS) }.isFailure) return {}
            return { if (lock.isHeld) runCatching { lock.release() } }
        }

        /** False when the platform refused the start; the window then does not open. */
        internal fun start(context: Context, tvName: String?, readyMode: Boolean = false): Boolean = try {
            context.startForegroundService(
                Intent(context, TvReadyService::class.java)
                    .setAction(ACTION_START)
                    .putExtra(EXTRA_TV, tvName)
                    .putExtra(EXTRA_READY, readyMode),
            )
            true
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException on API 31+, an IllegalStateException.
            FlickLog.w("library", "ready window start refused err=${e.javaClass.simpleName}")
            IncidentJournal.record("ready_window", "state" to "start_refused", "error" to e.javaClass.simpleName)
            false
        }

        /**
         * The running service redraws its notification for the cast state now. A plain start: it
         * is sent only while the service is promoted, so the app holds a foreground service.
         */
        internal fun refresh(context: Context) {
            if (!running) return
            try {
                context.startService(Intent(context, TvReadyService::class.java).setAction(ACTION_REFRESH))
            } catch (e: IllegalStateException) {
                FlickLog.d("library", "ready notification refresh refused err=${e.javaClass.simpleName}")
            }
        }

        /**
         * The running ready-mode service looks at its networks again and binds the doorbell if it
         * can. A plain start, sent only while the service is promoted: no new promotion, and no
         * notification posted again.
         */
        internal fun reevaluate(context: Context) {
            if (!running) return
            try {
                context.startService(Intent(context, TvReadyService::class.java).setAction(ACTION_REEVALUATE))
            } catch (e: IllegalStateException) {
                FlickLog.d("library", "ready reevaluate refused err=${e.javaClass.simpleName}")
            }
        }

        /**
         * Delivered as a start command rather than `stopService`, so it lands after the start
         * command that promoted the service and never ends one before `startForeground`.
         */
        internal fun stop(context: Context) {
            try {
                context.startService(Intent(context, TvReadyService::class.java).setAction(ACTION_STOP))
            } catch (e: IllegalStateException) {
                // Refused only while this app holds no foreground service, so nothing is running.
                FlickLog.d("library", "ready window stop refused err=${e.javaClass.simpleName}")
            }
        }

        private fun pendingFlags(): Int {
            var flags = PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) flags = flags or PendingIntent.FLAG_IMMUTABLE
            return flags
        }
    }
}
