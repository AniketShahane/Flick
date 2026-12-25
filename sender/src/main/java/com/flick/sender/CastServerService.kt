package com.flick.sender

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import androidx.core.app.ServiceCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import com.flick.sender.media.CastArtwork
import com.flick.sender.media.castArtwork
import com.flick.sender.net.CastRestBridge
import com.flick.sender.net.ControlProtocolV2
import com.flick.sender.net.RestPolicy
import com.flick.sender.net.WakeReason
import com.flick.sender.util.FlickLog
import com.flick.sender.util.IncidentJournal
import java.io.FileDescriptor
import java.io.PrintWriter
import java.security.SecureRandom
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground service that owns the [MediaHttpServer] for the life of a cast
 * session. Running the server here (with an ongoing notification and the
 * mediaPlayback foreground type) keeps serving alive while the TV plays and
 * while the phone's screen is off.
 *
 * It also owns the media notification: a Media3 [MediaSession] over [CastRemotePlayer],
 * which is what puts a scrubber and transport controls in the Android media-controls area
 * and on the lock screen. It is deliberately NOT a `MediaSessionService` — the generation,
 * ownership and teardown rules below are the most delicate code in this module and a
 * second lifecycle owner over the same instance would have to reproduce all of them.
 *
 * Opted in at class level rather than per member: `MediaSession`, `CommandButton` and
 * `MediaStyleNotificationHelper` are `@UnstableApi` across most of their surface, and the
 * receiver's precedent for that is a module-wide lint disable, which is broader still.
 */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class CastServerService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // The media notification's own scope. Main-immediate rather than IO because
    // CastRemotePlayer, the Media3 session it backs and the PlaybackSession its verbs
    // reach are all main-confined, and Media3 raises on a Player touched anywhere else.
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var httpServer: MediaHttpServer

    // The phone as a remote: a Player facade over the TV's state, and the platform media
    // session every media-control surface and media button actually talks to. Created for
    // the life of the service; the notification is styled with the session's token.
    private lateinit var remotePlayer: CastRemotePlayer
    private var mediaSession: MediaSession? = null
    private var notificationJob: Job? = null

    // What the last posted notification renders. A `state` frame arrives several times a
    // second; re-posting on each one would repaint the shade for a scrubber the platform
    // is already advancing from the session on its own.
    private var postedShape: CastNotificationPolicy.Shape? = null

    // Held only while serving. Guarded so acquire/release stay balanced across the
    // start (IO) and stop (main) threads even if they interleave.
    private val lockGuard = Any()
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    // Re-arms the CPU lock's timeout while one generation owns the locks and serves
    // ([WakeLockCeiling]). These three are read and written only under [lockGuard], beside
    // the acquire and release they extend. [lastServedAtMs] is on the monotonic clock.
    private var wakeRenewJob: Job? = null
    private var wakeRenewing = false
    private var lastServedAtMs = 0L
    private val resourceOwnership = GenerationResourceOwnership()

    // Takes the locks back after a settled pause let them go ([CastRestBridge]). Called on
    // the control socket's main thread, so the locks are re-taken off it: [lockGuard] can be
    // held for seconds by a relisten draining the old engine.
    private val onRestWake: (WakeReason) -> Unit = { reason -> serviceScope.launch { retakeLocks(reason) } }

    // The rest watchdog ([RestWatchdogReceiver]). Its own guard, never [lockGuard], so a TV
    // frame pushing the alarm back never waits behind a relisten; taken inside [lockGuard]
    // and never the other way round. A re-arm is made only while the bridge still rests, and
    // every wake has left the rest before it cancels, so a frame racing a wake cannot leave
    // an alarm armed behind the cancel.
    private val watchdogGuard = Any()
    private var watchdogArmed = false
    private var watchdogSetAtMs = 0L
    private val onRestingFrame: () -> Unit = { armRestWatchdog() }

    // The throughput sampler. It belongs to the service and not to a screen because the
    // only other caller of TransferTelemetry's fold is a LaunchedEffect inside the signal
    // sheet: with that sheet closed — which is nearly always — the byte counters keep
    // counting but the derived RATE never advances, so anything reading it would measure
    // nothing. This lives exactly as long as the served session does.
    private var samplerJob: Job? = null

    // Started on main, cancelled from whichever thread tears the cast down.
    @Volatile
    private var artworkJob: Job? = null

    // The LAN IP the live socket is bound to, so a later subtitle retarget composes
    // its URL against the same origin the video URL already uses.
    @Volatile
    private var servedHost: String? = null

    private val startGate = LatestStartGate()
    // Serializes lifecycle-wide effects (foreground notification and stopSelf) with
    // the generation transition. The slow socket work deliberately stays outside it
    // so a newer ACTION_START can supersede a blocked older start.
    private val teardownGuard = Any()

    override fun onCreate() {
        super.onCreate()
        httpServer = MediaHttpServer(this, (application as FlickApplication).coordinator.tvSubtitleRoutes)
        createNotificationChannel()
        remotePlayer = CastRemotePlayer(Looper.getMainLooper())
        mediaSession = createMediaSession()
        notificationJob = mainScope.launch {
            CastTransportState.state.collect(::onTransportChanged)
        }
        CastRestBridge.attach(onRestWake, onRestingFrame)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                val castId = intent.getStringExtra(EXTRA_CAST_ID)
                if (castId != null) stopCurrentCast(castId, startId)
                return START_NOT_STICKY
            }

            // The notification's own transport buttons. They exist for the releases whose
            // shade still renders a MediaStyle notification itself; from Android 13 the
            // media controls drive the session instead, and both reach the same verbs.
            // Delivered as ordinary start commands, exactly like ACTION_STOP — and legal
            // from the shade for the same reason it is: this service is already foreground.
            ACTION_PLAY_PAUSE -> {
                if (ownsCurrentCast(intent.getStringExtra(EXTRA_CAST_ID))) {
                    CastTransportState.togglePlaying()
                } else {
                    retireIfNothingIsCasting(startId)
                }
                return START_NOT_STICKY
            }

            ACTION_SKIP_BACK -> {
                if (ownsCurrentCast(intent.getStringExtra(EXTRA_CAST_ID))) {
                    CastTransportState.skip(-CastNotificationPolicy.SKIP_INCREMENT_MS)
                } else {
                    retireIfNothingIsCasting(startId)
                }
                return START_NOT_STICKY
            }

            ACTION_SKIP_FORWARD -> {
                if (ownsCurrentCast(intent.getStringExtra(EXTRA_CAST_ID))) {
                    CastTransportState.skip(CastNotificationPolicy.SKIP_INCREMENT_MS)
                } else {
                    retireIfNothingIsCasting(startId)
                }
                return START_NOT_STICKY
            }

            ACTION_RELISTEN -> {
                val castId = intent.getStringExtra(EXTRA_CAST_ID)
                val host = intent.getStringExtra(EXTRA_BIND_HOST)
                if (castId != null && host != null && ControlCastId.valid(castId)) relisten(castId, host)
                return START_NOT_STICKY
            }

            ACTION_SET_SUBTITLE -> {
                val castId = intent.getStringExtra(EXTRA_CAST_ID)
                if (castId != null && ControlCastId.valid(castId)) {
                    applySubtitle(castId, intent.getParcelableExtraCompat(EXTRA_SUBTITLE_URI))
                }
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val uri = intent.data
                val name = intent.getStringExtra(EXTRA_NAME)
                val size = intent.getLongExtra(EXTRA_SIZE, -1L)
                val castId = intent.getStringExtra(EXTRA_CAST_ID)
                val bindHost = intent.getStringExtra(EXTRA_BIND_HOST)
                val subtitleUri = intent.getParcelableExtraCompat(EXTRA_SUBTITLE_URI)

                // Fresh 128-bit token per ACTION_START: re-picking a video rotates it,
                // so a previously-shared URL stops working the moment the source changes.
                val token = newSessionToken()
                // The subtitle gets its own token from the same generator, so revoking
                // or swapping it can never widen what the video token already grants.
                val subtitle = subtitleUri?.let { MediaHttpServer.SubtitleSource(it, newSessionToken()) }

                // A foreground service MUST post its notification promptly, so do
                // it synchronously before any I/O.
                if (castId == null || !ControlCastId.valid(castId)) return START_NOT_STICKY
                val session = synchronized(teardownGuard) {
                    startGate.begin(castId).also { startInForeground(buildNotification(castId)) }
                }

                // Two different faults wearing one branch: an address this phone does not
                // own is no LAN to serve on, while a missing URI is this app handing its
                // own service nothing. The coordinator draws a different face for each.
                if (bindHost == null || !NetworkUtils.isOwnedLanIpv4(bindHost)) {
                    failCurrentStart(session, startId, SourceFault.NO_LAN_ADDRESS, getString(R.string.error_no_lan))
                    return START_NOT_STICKY
                }
                if (uri == null) {
                    // Not the bind failure: nothing was bound, and its face names a port
                    // another app is holding — a fabricated cause for this app handing its
                    // own service a start with no film in it. `unknown` raised locally is
                    // the honest floor, and the coordinator draws the local generic body.
                    failCurrentStart(session, startId, "unknown", getString(R.string.error_generic_title))
                    return START_NOT_STICKY
                }
                startArtwork(session, uri)

                serviceScope.launch {
                    if (!startGate.isLatest(session)) return@launch
                    if (!NetworkUtils.isOwnedLanIpv4(bindHost)) {
                        failCurrentStart(session, startId, SourceFault.NO_LAN_ADDRESS, getString(R.string.error_no_lan))
                        return@launch
                    }
                    if (!startGate.isLatest(session)) return@launch
                    try {
                        var started = false
                        synchronized(lockGuard) {
                            if (startGate.isLatest(session)) {
                                // Bind to the LAN IP only (never 0.0.0.0): removes the
                                // loopback co-resident-app vector and lets the handler
                                // pin the Host header to this address.
                                resourceOwnership.claimServer(session)
                                httpServer.start(uri, token, subtitle, bindHost)
                                if (!startGate.isLatest(session)) {
                                    closeResourcesOwnedByLocked(session)
                                    return@synchronized
                                }
                                TransferTelemetry.reset()
                                startSampler()
                                resourceOwnership.claimLocks(session)
                                acquireLocks(session)
                                servedHost = bindHost
                                if (!startGate.runIfLatest(session) {
                                        // Published BEFORE RUNNING: the coordinator waits on
                                        // RUNNING, so the subtitle capability must already be
                                        // visible by the time that wait returns.
                                        SubtitleServingState.publish(castId, subtitleUrl(bindHost, subtitle))
                                        ServerStateHolder.setRunning(castId, name, size, bindHost, token)
                                    }
                                ) {
                                    closeResourcesOwnedByLocked(session)
                                } else {
                                    started = true
                                }
                            }
                        }
                        if (!started) return@launch
                    } catch (e: Exception) {
                        failCurrentStart(session, startId, SourceFault.BIND_FAILED, getString(R.string.error_server_start))
                    }
                }
                return START_NOT_STICKY
            }

            else -> {
                // An unknown relaunch must not tear down an active newer generation.
                return START_NOT_STICKY
            }
        }
    }

    override fun dump(fd: FileDescriptor?, writer: PrintWriter?, args: Array<out String>?) {
        IncidentJournal.dump(writer ?: return)
    }

    override fun onDestroy() {
        synchronized(teardownGuard) {
            startGate.clear()
            closeAllResources()
        }
        CastRestBridge.detach(onRestWake)
        cancelRestWatchdog()
        // Released before the scope that drives it: a live platform session outliving the
        // cast is what leaves a dead transport card on the lock screen.
        notificationJob?.cancel()
        notificationJob = null
        mediaSession?.release()
        mediaSession = null
        mainScope.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    /**
     * Attach, swap or revoke the sideloaded subtitle of the live cast. Only the
     * generation that currently owns the socket may repoint it, so a late intent from
     * a superseded cast can never re-arm a capability that teardown revoked.
     */
    private fun applySubtitle(castId: String, uri: Uri?) {
        synchronized(teardownGuard) {
            val session = startGate.current()
            if (session == null || session.castId != castId) return
            val host = servedHost ?: return
            val subtitle = uri?.let { MediaHttpServer.SubtitleSource(it, newSessionToken()) }
            val applied = synchronized(lockGuard) { httpServer.setSubtitle(subtitle) }
            if (!applied) return
            SubtitleServingState.publish(castId, subtitleUrl(host, subtitle))
            // Length only, and never the file: the token itself is the capability.
            FlickLog.i(
                "bind",
                if (subtitle == null) "subtitle revoked" else "subtitle armed tokenLen=${subtitle.token.length}",
            )
        }
    }

    /**
     * Listen again on [host] for [castId], keeping the port and the token the TV's URL names.
     *
     * Only for the generation still serving that cast on that same address: a changed
     * address is a URL nobody can reach, and the coordinator re-casts for that instead.
     * Off the main thread, because stopping the old engine blocks while it drains.
     */
    private fun relisten(castId: String, host: String) {
        serviceScope.launch {
            val session = synchronized(teardownGuard) {
                startGate.current()?.takeIf { it.castId == castId && servedHost == host }
            } ?: return@launch
            if (!NetworkUtils.isOwnedLanIpv4(host)) return@launch
            synchronized(lockGuard) {
                if (!startGate.isLatest(session)) return@launch
                try {
                    IncidentJournal.record("media_relisten", "listening" to httpServer.relisten())
                } catch (e: Exception) {
                    FlickLog.w("bind", "media server relisten failed ${e.javaClass.simpleName}")
                    IncidentJournal.record("media_relisten", "listening" to false, "error" to e.javaClass.simpleName)
                }
            }
        }
    }

    private fun subtitleUrl(host: String, subtitle: MediaHttpServer.SubtitleSource?): String? =
        subtitle?.let { "http://$host:$SERVER_PORT/s/${it.token}" }

    private fun stopCurrentCast(castId: String, startId: Int) {
        synchronized(teardownGuard) {
            val session = startGate.stop(castId) ?: return
            closeResourcesOwnedBy(session)
            stopArtwork()
            ServerStateHolder.setIdle()
            ServerStateHolder.publishTerminal(session, SourceServerTerminalKind.STOPPED)
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelfResult(startId)
        }
    }

    /**
     * [code] is what the coordinator draws a face from; [message] stays the diagnostics
     * record it always was, and the two must name the same fault.
     */
    private fun failCurrentStart(session: CastGeneration, startId: Int, code: String, message: String) {
        synchronized(teardownGuard) {
            // A stale failure can only clean up work it created. It must never set
            // ERROR, remove the notification, or stop a newer cast.
            if (!startGate.invalidateIfLatest(session)) {
                closeResourcesOwnedBy(session)
                return
            }
            closeResourcesOwnedBy(session)
            stopArtwork()
            ServerStateHolder.setError(session.castId, message)
            ServerStateHolder.publishTerminal(
                session,
                SourceServerTerminalKind.FAILED,
                code,
            )
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelfResult(startId)
        }
    }

    private fun closeResourcesOwnedBy(session: CastGeneration) {
        synchronized(lockGuard) { closeResourcesOwnedByLocked(session) }
    }

    private fun closeResourcesOwnedByLocked(session: CastGeneration) {
        val release = resourceOwnership.release(session)
        if (release.locks) {
            releaseLocks()
        }
        if (release.server) {
            stopSampler()
            httpServer.stop()
            TransferTelemetry.serverStopped()
            // Tearing down the socket is what revokes the subtitle token; drop the
            // published URL in the same step so nothing can advertise a dead capability.
            servedHost = null
            SubtitleServingState.clear()
        }
    }

    private fun closeAllResources() {
        synchronized(lockGuard) {
            resourceOwnership.releaseAll()
            releaseLocks()
            stopSampler()
            stopArtwork()
            httpServer.stop()
            TransferTelemetry.serverStopped()
            servedHost = null
            SubtitleServingState.clear()
        }
    }

    // --- Throughput sampler -------------------------------------------------

    /**
     * Tick the transfer fold once a second for as long as bytes can move. One second is
     * the resolution the capacity verdict is written against; anything slower averages a
     * buffer fill together with the throttle that follows it.
     */
    private fun startSampler() {
        samplerJob?.cancel()
        samplerJob = serviceScope.launch {
            while (isActive) {
                delay(SAMPLE_INTERVAL_MS)
                if (TransferTelemetry.sampleNow().bytes > 0L) onBytesServed() else restIfSettled()
            }
        }
    }

    private fun stopSampler() {
        samplerJob?.cancel()
        samplerJob = null
    }

    // --- Notification artwork -----------------------------------------------

    /**
     * Decode the film's own still and give it to the media notification and the platform
     * session — the album art of a cast.
     *
     * Deliberately NOT on the foreground-start path. A foreground service has to post its
     * notification promptly and a frame costs a decode, so the first post goes out with no
     * art and this replaces it in place when the still lands. The still itself is chosen by
     * the same rule the library's tiles are, off the same single-threaded dispatcher, so it
     * can never fan out against the socket that is about to stream the very same file —
     * and a file the user reached through the grid has usually had its frame chosen already.
     *
     * Nothing here can fail loudly: no still simply means the notification the service has
     * always posted.
     */
    private fun startArtwork(session: CastGeneration, uri: Uri) {
        artworkJob?.cancel()
        artworkJob = mainScope.launch {
            val artwork = castArtwork(applicationContext, uri) ?: return@launch
            synchronized(teardownGuard) {
                // Under the guard for onTransportChanged's reason: a still arriving beside
                // a teardown must not re-post a notification that was just taken away.
                if (!startGate.isLatest(session)) return@launch
                CastArtworkState.publish(session.castId, artwork)
                getSystemService(NotificationManager::class.java)
                    ?.notify(NOTIF_ID, buildNotification(session.castId))
            }
            // Outside the guard, as the transport's own refresh is: this re-enters Media3.
            remotePlayer.refresh()
        }
    }

    /**
     * Retire the still with the cast it belongs to. Deliberately not part of the
     * generation-scoped resource release, which a SUPERSEDED start also runs on its way
     * out: that would cancel the artwork of the very cast that replaced it.
     */
    private fun stopArtwork() {
        artworkJob?.cancel()
        artworkJob = null
        CastArtworkState.clear()
    }

    // --- Wake / Wi-Fi locks -------------------------------------------------

    /**
     * Take the Wi-Fi and CPU locks that keep the server serving at full rate with
     * the screen off. Both are non-reference-counted, so re-arming while already held
     * (the re-target case) never needs a second release.
     */
    private fun acquireLocks(session: CastGeneration) {
        synchronized(lockGuard) {
            if (wifiLock == null) wifiLock = newWifiLock()
            if (wakeLock == null) wakeLock = newWakeLock()
            wifiLock?.let { if (!it.isHeld) it.acquire() }
            // A safety timeout so a lifecycle bug can never pin the CPU forever, renewed
            // below only while the cast serves, so a cast left idle still lapses. Re-acquired
            // on every start even when held: on a non-reference-counted lock that replaces
            // the pending timed release.
            lastServedAtMs = SystemClock.elapsedRealtime()
            wakeLock?.acquire(WakeLockCeiling.TIMEOUT_MS)
            startWakeRenewal(session)
            CastRestBridge.begin(lastServedAtMs)
        }
    }

    /**
     * Re-arms the CPU lock every [WakeLockCeiling.RENEW_MS] while [session] owns the locks
     * and [WakeLockCeiling.renews] says the cast still serves; otherwise it ends and leaves
     * the lock to lapse. The check runs under [lockGuard], where [releaseLocks] cancels this
     * job: a renewal that woke beside a release finds itself cancelled and never re-acquires
     * behind it. Callers hold [lockGuard].
     */
    private fun startWakeRenewal(session: CastGeneration) {
        wakeRenewJob?.cancel()
        wakeRenewing = true
        wakeRenewJob = serviceScope.launch {
            while (true) {
                delay(WakeLockCeiling.RENEW_MS)
                synchronized(lockGuard) {
                    if (!isActive || !resourceOwnership.ownsLocks(session)) return@launch
                    val nowMs = SystemClock.elapsedRealtime()
                    if (!WakeLockCeiling.renews(lastServedAtMs, nowMs)) {
                        wakeRenewing = false
                        FlickLog.i("cast", "wake lock lapsing idleMs=${nowMs - lastServedAtMs}")
                        return@launch
                    }
                    wakeLock?.acquire(WakeLockCeiling.TIMEOUT_MS)
                }
            }
        }
    }

    /**
     * The sampler saw video bytes leave: the cast is active, and a CPU lock left to lapse
     * is taken again for the generation that owns the locks, never for one that does not.
     */
    private fun onBytesServed() {
        synchronized(lockGuard) {
            lastServedAtMs = SystemClock.elapsedRealtime()
            val owner = resourceOwnership.locksHolder()
            if (owner != null) {
                CastRestBridge.activityTaken(WakeReason.SERVING, lastServedAtMs)?.let {
                    retakeLocksLocked(owner, it)
                    return
                }
            }
            if (!WakeLockCeiling.reacquires(owned = owner != null, renewing = wakeRenewing) || owner == null) return
            if (wakeLock == null) wakeLock = newWakeLock()
            wakeLock?.acquire(WakeLockCeiling.TIMEOUT_MS)
            startWakeRenewal(owner)
            FlickLog.i("cast", "wake lock reacquired reason=serving")
        }
    }

    /** Release both locks. Safe to call when they were never acquired. */
    private fun releaseLocks() {
        synchronized(lockGuard) {
            CastRestBridge.end()?.let(::journalWake)
            cancelRestWatchdog()
            releaseHeldLocksLocked()
        }
    }

    private fun releaseHeldLocksLocked() {
        wakeRenewJob?.cancel()
        wakeRenewJob = null
        wakeRenewing = false
        wifiLock?.let { if (it.isHeld) it.release() }
        wakeLock?.let { if (it.isHeld) it.release() }
    }

    /**
     * Let both locks go while the film sits in a settled pause ([com.flick.sender.net.RestPolicy]).
     * The foreground service, the media server, the control and library sockets and the cast
     * all stay exactly as they are; [CastRestBridge] takes the locks back on the first sign
     * the phone is needed. Asked on every sampler tick that served nothing, under [lockGuard]
     * so a wake racing it re-takes the locks only after this has let them go.
     */
    private fun restIfSettled() {
        synchronized(lockGuard) {
            if (resourceOwnership.locksHolder() == null) return
            val pausedMs = CastRestBridge.enterIfDue(SystemClock.elapsedRealtime()) ?: return
            // Armed while the CPU lock is still held: once it goes, the phone may sleep
            // before the alarm is set, and a TV gone quiet sends no frame to set it.
            armRestWatchdog()
            releaseHeldLocksLocked()
            FlickLog.i("cast", "locks rest pausedMs=$pausedMs")
            IncidentJournal.record("locks_rest", "paused_ms" to pausedMs)
        }
    }

    private fun retakeLocks(reason: WakeReason) {
        synchronized(lockGuard) {
            val owner = resourceOwnership.locksHolder() ?: return
            retakeLocksLocked(owner, reason)
        }
    }

    /** Both locks back for [owner], with the renewal a serving cast runs. Callers hold [lockGuard]. */
    private fun retakeLocksLocked(owner: CastGeneration, reason: WakeReason) {
        if (wifiLock == null) wifiLock = newWifiLock()
        if (wakeLock == null) wakeLock = newWakeLock()
        wifiLock?.let { if (!it.isHeld) it.acquire() }
        wakeLock?.acquire(WakeLockCeiling.TIMEOUT_MS)
        startWakeRenewal(owner)
        cancelRestWatchdog()
        journalWake(reason)
    }

    /** Arm the rest watchdog, or push it back; nothing once the rest is over. */
    private fun armRestWatchdog() {
        synchronized(watchdogGuard) {
            if (!CastRestBridge.resting.value) return
            val now = SystemClock.elapsedRealtime()
            if (watchdogArmed && !RestPolicy.watchdogPushDue(watchdogSetAtMs, now)) return
            if (!RestWatchdogReceiver.arm(this)) return
            watchdogSetAtMs = now
            if (!watchdogArmed) {
                watchdogArmed = true
                FlickLog.i("cast", "rest watchdog armed")
            }
        }
    }

    private fun cancelRestWatchdog() {
        synchronized(watchdogGuard) {
            if (!watchdogArmed) return
            watchdogArmed = false
            watchdogSetAtMs = 0L
            RestWatchdogReceiver.cancel(this)
        }
    }

    private fun journalWake(reason: WakeReason) {
        FlickLog.i("cast", "locks wake reason=${reason.journalName}")
        IncidentJournal.record("locks_wake", "reason" to reason.journalName)
    }

    // FULL_HIGH_PERF is requested, but from API 34 the platform silently treats it as
    // FULL_LOW_LATENCY, which holds only while this app is foreground with the screen on.
    // No public API keeps Wi-Fi out of power save with the screen off, so on those
    // releases a screen-off cast serves under power save and the lock is kept for the
    // releases and screen-on time it still covers.
    @Suppress("DEPRECATION")
    private fun newWifiLock(): WifiManager.WifiLock? {
        val wifiManager = applicationContext.getSystemService(WifiManager::class.java) ?: return null
        return wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, WIFI_LOCK_TAG).apply {
            setReferenceCounted(false)
        }
    }

    private fun newWakeLock(): PowerManager.WakeLock? {
        val powerManager = getSystemService(PowerManager::class.java) ?: return null
        return powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
        }
    }

    // --- Session token ------------------------------------------------------

    /**
     * Mint a fresh 128-bit session token: 16 SecureRandom bytes, URL-safe base64
     * with no padding/newlines, giving a compact (~22-char) path segment free of
     * '+', '/', '=' so it drops straight into the cast URL.
     */
    private fun newSessionToken(): String {
        val bytes = ByteArray(TOKEN_BYTES)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(
            bytes,
            Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP,
        )
    }

    // --- Notification -------------------------------------------------------

    private fun startInForeground(notification: Notification) {
        ServiceCompat.startForeground(
            this,
            NOTIF_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
        )
    }

    /**
     * The cast changed. Media3 re-reads the facade so every media-control surface follows
     * the TV, and the notification itself is re-posted only when what it draws changed.
     *
     * Under [teardownGuard] for the reason the guard exists: it serializes the foreground
     * notification with the generation transition, so a frame arriving beside a teardown
     * can never re-post a notification `STOP_FOREGROUND_REMOVE` has just taken away.
     */
    private fun onTransportChanged(snapshot: CastTransportSnapshot?) {
        remotePlayer.refresh()
        synchronized(teardownGuard) {
            val castId = startGate.current()?.castId ?: return
            if (CastNotificationPolicy.shape(snapshotFor(castId, snapshot)) == postedShape) return
            getSystemService(NotificationManager::class.java)
                ?.notify(NOTIF_ID, buildNotification(castId))
        }
    }

    /** A snapshot belongs to the notification only while it names the generation that owns it. */
    private fun snapshotFor(castId: String, snapshot: CastTransportSnapshot?) =
        snapshot?.takeIf { it.castId == castId }

    private fun buildNotification(castId: String): Notification {
        val snapshot = snapshotFor(castId, CastTransportState.state.value)
        postedShape = CastNotificationPolicy.shape(snapshot)
        return buildCastNotification(
            context = this,
            channelId = CHANNEL_ID,
            session = mediaSession,
            snapshot = snapshot,
            intents = notificationIntents(castId),
            artwork = CastArtworkState.artworkFor(castId)?.bitmap,
        )
    }

    /**
     * One immutable PendingIntent per verb per cast id. The cast id is in the data URI as
     * well as the extra, because `Intent.filterEquals` — which is what the platform keys a
     * PendingIntent on — never looks at extras: without it the four verbs of one cast, and
     * the same verb of two casts, would collapse into a single intent.
     */
    private fun notificationIntents(castId: String): CastNotificationIntents {
        // Asked for on every rebuild of the notification and unchanged within a cast; each
        // one built is a binder call to the system.
        cachedIntents?.takeIf { it.first == castId }?.let { return it.second }
        return newNotificationIntents(castId).also { cachedIntents = castId to it }
    }

    @Volatile private var cachedIntents: Pair<String, CastNotificationIntents>? = null

    private fun newNotificationIntents(castId: String): CastNotificationIntents {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return CastNotificationIntents(
            open = PendingIntent.getActivity(this, REQ_OPEN, openIntent, pendingFlags()),
            stop = servicePending(castId, ACTION_STOP, "flick-stop"),
            playPause = servicePending(castId, ACTION_PLAY_PAUSE, "flick-playpause"),
            skipBack = servicePending(castId, ACTION_SKIP_BACK, "flick-back"),
            skipForward = servicePending(castId, ACTION_SKIP_FORWARD, "flick-forward"),
        )
    }

    private fun servicePending(castId: String, action: String, scheme: String): PendingIntent {
        val intent = Intent(this, CastServerService::class.java).setAction(action)
            .putExtra(EXTRA_CAST_ID, castId).setData(Uri.parse("$scheme://$castId"))
        return PendingIntent.getService(this, castId.hashCode(), intent, pendingFlags())
    }

    /** A transport tap is spent only by the generation that is still serving this cast. */
    private fun ownsCurrentCast(castId: String?): Boolean =
        castId != null && synchronized(teardownGuard) { startGate.current()?.castId == castId }

    /**
     * A transport tap can outlive the cast it was posted for: the shade keeps drawing
     * until the removal lands, so the platform re-creates a service it has already
     * stopped just to deliver the queued intent. Nothing owns that instance and no
     * other path retires it — `START_NOT_STICKY` only governs re-delivery — so it
     * would linger with an idle media session until the system reclaimed it.
     *
     * Only a genuinely idle service retires. A tap belonging to a superseded cast that
     * a newer one replaced must leave the newer cast alone.
     */
    private fun retireIfNothingIsCasting(startId: Int) {
        synchronized(teardownGuard) {
            if (startGate.current() == null) stopSelfResult(startId)
        }
    }

    /**
     * A Media3 session this device would not give us costs the transport, never the cast:
     * the plain ongoing notification and the serving socket behind it are unaffected.
     */
    private fun createMediaSession(): MediaSession? = try {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        MediaSession.Builder(this, remotePlayer)
            .setId(MEDIA_SESSION_ID)
            .setSessionActivity(
                PendingIntent.getActivity(this, REQ_OPEN, openIntent, pendingFlags()),
            )
            .setMediaButtonPreferences(castMediaButtonPreferences(this))
            .build()
    } catch (e: Exception) {
        FlickLog.w("cast", "media session unavailable err=${e.javaClass.simpleName}")
        null
    }

    /**
     * IMPORTANCE_LOW is deliberate and unchanged. The media-controls surface keys on a
     * MediaStyle notification carrying a platform session token, never on importance, so
     * raising it would buy the transport nothing and cost an ongoing, silent-by-nature row
     * a sound and heads-up eligibility. The platform also keeps the user's own setting for
     * a channel that already exists, so a change here would only ever reach fresh installs.
     */
    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    companion object {
        private const val CHANNEL_ID = "cast_server"
        private const val NOTIF_ID = 42
        private const val REQ_OPEN = 1
        private const val MEDIA_SESSION_ID = "flick-cast"

        private const val WIFI_LOCK_TAG = "flick:cast-wifi"
        private const val WAKE_LOCK_TAG = "flick:cast-wake"
        private const val SAMPLE_INTERVAL_MS = 1_000L

        // 16 bytes = 128 bits of SecureRandom entropy per session token.
        private const val TOKEN_BYTES = 16

        const val ACTION_START = "com.flick.sender.action.START"
        const val ACTION_STOP = "com.flick.sender.action.STOP"
        const val ACTION_SET_SUBTITLE = "com.flick.sender.action.SET_SUBTITLE"
        private const val ACTION_RELISTEN = "com.flick.sender.action.RELISTEN"
        private const val ACTION_PLAY_PAUSE = "com.flick.sender.action.PLAY_PAUSE"
        private const val ACTION_SKIP_BACK = "com.flick.sender.action.SKIP_BACK"
        private const val ACTION_SKIP_FORWARD = "com.flick.sender.action.SKIP_FORWARD"
        private const val EXTRA_NAME = "com.flick.sender.extra.NAME"
        private const val EXTRA_SIZE = "com.flick.sender.extra.SIZE"
        private const val EXTRA_CAST_ID = "com.flick.sender.extra.CAST_ID"
        private const val EXTRA_BIND_HOST = "com.flick.sender.extra.BIND_HOST"
        private const val EXTRA_SUBTITLE_URI = "com.flick.sender.extra.SUBTITLE_URI"

        private fun pendingFlags(): Int {
            var flags = PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                flags = flags or PendingIntent.FLAG_IMMUTABLE
            }
            return flags
        }

        /**
         * Start (or re-target) the foreground media server for [uri], answering whether
         * the start command left this phone at all — see [startForegroundServiceCompat].
         */
        fun start(
            context: Context,
            castId: String,
            uri: Uri,
            name: String?,
            size: Long,
            bindHost: String,
            subtitleUri: Uri? = null,
        ): Boolean {
            val intent = Intent(context, CastServerService::class.java).apply {
                action = ACTION_START
                data = uri
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                putExtra(EXTRA_NAME, name)
                putExtra(EXTRA_SIZE, size)
                putExtra(EXTRA_CAST_ID, castId)
                putExtra(EXTRA_BIND_HOST, bindHost)
                putExtra(EXTRA_SUBTITLE_URI, subtitleUri)
            }
            return startForegroundServiceCompat(context, intent)
        }

        /**
         * Attach, swap or (with a null [subtitleUri]) revoke the sideloaded subtitle of
         * the running cast. Delivered as a plain start command like [stop]; the caller
         * must already know the service is serving [castId].
         */
        fun setSubtitle(context: Context, castId: String, subtitleUri: Uri?) {
            val intent = Intent(context, CastServerService::class.java)
                .setAction(ACTION_SET_SUBTITLE)
                .putExtra(EXTRA_CAST_ID, castId)
                .putExtra(EXTRA_SUBTITLE_URI, subtitleUri)
            deliverToRunningService(context, intent, "setSubtitle")
        }

        /**
         * Ask the service serving [castId] to listen on [host] again, same port and token.
         * Delivered as a plain start command like [stop]: a cast is being served, so the
         * service is already foreground.
         */
        fun relisten(context: Context, castId: String, host: String) {
            val intent = Intent(context, CastServerService::class.java)
                .setAction(ACTION_RELISTEN)
                .putExtra(EXTRA_CAST_ID, castId)
                .putExtra(EXTRA_BIND_HOST, host)
            deliverToRunningService(context, intent, "relisten")
        }

        @Suppress("DEPRECATION")
        private fun Intent.getParcelableExtraCompat(key: String): Uri? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                getParcelableExtra(key, Uri::class.java)
            } else {
                getParcelableExtra(key) as? Uri
            }

        /** Stop the media server and dismiss the foreground notification. */
        fun stop(context: Context, castId: String) {
            val intent = Intent(context, CastServerService::class.java).setAction(ACTION_STOP).putExtra(EXTRA_CAST_ID, castId)
            // Delivered as a normal start command; the service tears itself down.
            deliverToRunningService(context, intent, "stop")
        }

        /**
         * A plain start command aimed at a service that is supposed to ALREADY be
         * running, with the one refusal that is not an error swallowed.
         *
         * From API 31 a background start throws [android.app.BackgroundServiceStartNotAllowedException],
         * an [IllegalStateException]. `cleanup()` runs off state changes rather than off
         * a screen, so it fires while the app is cached — a control socket that dies
         * minutes after a cast ended reaches here with no foreground service alive, and
         * an uncaught throw killed the process on a real phone (08-11, PID 19400,
         * `procs:0 bg:+5m21s`, from a StateFlow collect on the main thread).
         *
         * Swallowing is right by construction rather than by convenience: the refusal
         * is the platform stating the app holds no foreground service, which for this
         * app means the media server is already down. There is nothing left to stop and
         * no cast left to retitle. Only that exception is caught — anything else is a
         * real fault and still crashes.
         */
        private fun deliverToRunningService(context: Context, intent: Intent, verb: String) {
            try {
                context.startService(intent)
            } catch (e: IllegalStateException) {
                FlickLog.w("http", "service command refused verb=$verb err=${e.javaClass.simpleName}")
            }
        }

        /**
         * The START half of the refusal [deliverToRunningService] already swallows, and the
         * more dangerous half: from API 31 a foreground-service start made while the app is
         * in the background throws [android.app.ForegroundServiceStartNotAllowedException],
         * an [IllegalStateException], and an uncaught one kills the process rather than the
         * cast. Nothing has been bound or served when it fires, so false is the whole of
         * what happened and the caller draws a face that says exactly that.
         *
         * Only that refusal is caught. Anything else is a real fault and still crashes.
         */
        private fun startForegroundServiceCompat(context: Context, intent: Intent): Boolean = try {
            // minSdk is 26 (O), so startForegroundService is always available.
            context.startForegroundService(intent)
            true
        } catch (e: IllegalStateException) {
            FlickLog.w("bind", "service start refused err=${e.javaClass.simpleName}")
            false
        }
    }
}

private object ControlCastId { fun valid(value: String) = ControlProtocolV2.id(value) }

/**
 * Whether this process may start a foreground service right now.
 *
 * From API 31 it may not while it is in the background, and the platform answers that with
 * a throw rather than a refusal. [importance] is the process state the app can read of
 * itself without a permission; [ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE]
 * is the floor because it is the last state that still means a window of this app is on
 * screen — a service already running foreground sits above it, which is why an ordinary
 * re-target mid-cast never reaches this question.
 *
 * It is a bound and not a guarantee: the app can be backgrounded between this answer and
 * the start, and there are exemptions this cannot see. The catch in
 * `startForegroundServiceCompat` is what makes either kind of miss survivable.
 */
internal fun foregroundStartAllowed(sdkInt: Int, importance: Int): Boolean =
    sdkInt < Build.VERSION_CODES.S ||
        importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE

/** This process's own importance, as the platform currently reports it. */
internal fun currentProcessImportance(): Int {
    val state = ActivityManager.RunningAppProcessInfo()
    ActivityManager.getMyMemoryState(state)
    return state.importance
}

/**
 * Process-wide publication of the still the media notification and the platform session
 * draw, bridging the service that decodes it to [CastRemotePlayer] exactly as
 * [SubtitleServingState] bridges the subtitle.
 *
 * Keyed by cast id and read by it: a re-target mints a new one, and the frame of the film
 * that was playing a moment ago must never be the art of the film that replaced it. It
 * holds one small bitmap for as long as a cast runs, and teardown drops it.
 */
internal object CastArtworkState {

    private class Published(val castId: String, val artwork: CastArtwork)

    @Volatile
    private var published: Published? = null

    fun publish(castId: String, artwork: CastArtwork) {
        published = Published(castId, artwork)
    }

    /** Null unless [castId] is the cast this still was decoded for. */
    fun artworkFor(castId: String?): CastArtwork? =
        published?.takeIf { it.castId == castId }?.artwork

    fun clear() {
        published = null
    }
}

/**
 * Process-wide publication of the sideloaded-subtitle capability the media server is
 * currently serving, bridging the service to the cast coordinator exactly as
 * [ServerStateHolder] bridges the video half. It is separate from that state because
 * a subtitle can be attached, swapped or revoked without disturbing the video session
 * it rides on, and each of those mints or retires its own token.
 */
internal object SubtitleServingState {

    /** [url] is null when the cast is serving no subtitle (never attached, or revoked). */
    data class Served(val castId: String, val revision: Long, val url: String?)

    private val _state = MutableStateFlow<Served?>(null)
    val state: StateFlow<Served?> = _state.asStateFlow()

    private var revision = 0L

    /** Monotonic counter so a waiter can tell a fresh publication from the one it saw. */
    @Synchronized
    fun revision(): Long = revision

    @Synchronized
    fun publish(castId: String, url: String?) {
        _state.value = Served(castId, ++revision, url)
    }

    @Synchronized
    fun clear() {
        ++revision
        _state.value = null
    }
}
