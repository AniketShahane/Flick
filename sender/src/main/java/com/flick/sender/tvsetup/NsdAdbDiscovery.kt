package com.flick.sender.tvsetup

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ext.SdkExtensions
import androidx.annotation.RequiresExtension
import com.flick.sender.net.PairLaunch
import com.flick.sender.util.FlickLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.util.ArrayDeque

/** The adb services TVs on the LAN advertise, while something wants to know. */
internal interface AdbServiceDiscovery {
    val services: StateFlow<List<DiscoveredAdbService>>
    fun start()
    fun stop()
}

/**
 * Browses Wireless debugging's two mDNS types. Only private IPv4 hosts are kept: setup dials
 * nothing else. Legacy resolves are serialized because the platform allows one per client.
 */
internal class NsdAdbDiscovery(context: Context) : AdbServiceDiscovery {
    private val appContext = context.applicationContext
    private val nsd = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager

    private val _services = MutableStateFlow<List<DiscoveredAdbService>>(emptyList())
    override val services: StateFlow<List<DiscoveredAdbService>> = _services.asStateFlow()

    private val lock = Any()
    private val handler = Handler(Looper.getMainLooper())

    // Moves on every start and stop, so a callback from an earlier browse changes nothing.
    private var generation = 0L
    private val listeners = mutableListOf<NsdManager.DiscoveryListener>()
    private val found = LinkedHashMap<Key, DiscoveredAdbService>()
    private val pending = ArrayDeque<Pair<DiscoveredAdbService.Kind, NsdServiceInfo>>()
    private var resolving = false
    private val monitors = HashMap<Key, NsdManager.ServiceInfoCallback>()

    private data class Key(val kind: DiscoveredAdbService.Kind, val name: String)

    override fun start() {
        synchronized(lock) {
            if (listeners.isNotEmpty()) return
            val gen = ++generation
            for (kind in DiscoveredAdbService.Kind.entries) {
                val listener = browseListener(kind, gen)
                listeners += listener
                runCatching { nsd.discoverServices(typeOf(kind), NsdManager.PROTOCOL_DNS_SD, listener) }
                    .onFailure { FlickLog.w("tvsetup", "browse refused kind=${kind.name.lowercase()}") }
            }
            FlickLog.i("tvsetup", "browse started")
        }
    }

    override fun stop() {
        synchronized(lock) {
            if (listeners.isEmpty()) return
            generation++
            listeners.forEach { runCatching { nsd.stopServiceDiscovery(it) } }
            listeners.clear()
            pending.clear()
            monitors.keys.toList().forEach(::dropMonitor)
            found.clear()
            _services.value = emptyList()
            FlickLog.i("tvsetup", "browse stopped")
        }
    }

    private fun browseListener(kind: DiscoveredAdbService.Kind, gen: Long) = object : NsdManager.DiscoveryListener {
        override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
            FlickLog.w("tvsetup", "browse failed kind=${kind.name.lowercase()} code=$errorCode")
        }
        override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) = Unit
        override fun onDiscoveryStarted(serviceType: String?) = Unit
        override fun onDiscoveryStopped(serviceType: String?) = Unit

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            synchronized(lock) {
                if (gen != generation) return
                if (serviceInfo.serviceType?.contains(matchOf(kind)) != true) return
                val name = serviceInfo.serviceName ?: return
                FlickLog.i("tvsetup", "browse found kind=${kind.name.lowercase()}")
                if (!monitor(kind, name, serviceInfo, gen)) {
                    pending.addLast(kind to serviceInfo)
                    pumpResolve()
                }
            }
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            synchronized(lock) {
                if (gen != generation) return
                val key = Key(kind, serviceInfo.serviceName ?: return)
                dropMonitor(key)
                if (found.remove(key) != null) publish()
            }
        }
    }

    /** Callers hold [lock]. */
    private fun pumpResolve() {
        if (resolving) return
        val (kind, info) = pending.pollFirst() ?: return
        resolving = true
        resolve(kind, info, generation, attempt = 1)
    }

    /** Callers hold [lock] and have set [resolving]. */
    private fun resolve(kind: DiscoveredAdbService.Kind, info: NsdServiceInfo, gen: Long, attempt: Int) {
        val listener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                FlickLog.w("tvsetup", "resolve failed kind=${kind.name.lowercase()} code=$errorCode attempt=$attempt")
                synchronized(lock) {
                    // The app's cast discovery shares this NsdManager client and its one legacy resolve.
                    if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE && attempt < RESOLVE_ATTEMPTS && gen == generation) {
                        handler.postDelayed({ retryResolve(kind, info, gen, attempt + 1) }, RESOLVE_BACKOFF_MS * attempt)
                        return
                    }
                    resolving = false
                    pumpResolve()
                }
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                synchronized(lock) {
                    resolving = false
                    if (gen == generation) record(kind, serviceInfo)
                    pumpResolve()
                }
            }
        }
        @Suppress("DEPRECATION")
        runCatching { nsd.resolveService(info, listener) }.onFailure {
            resolving = false
            pumpResolve()
        }
    }

    private fun retryResolve(kind: DiscoveredAdbService.Kind, info: NsdServiceInfo, gen: Long, attempt: Int) {
        synchronized(lock) {
            if (gen == generation) {
                resolve(kind, info, gen, attempt)
            } else {
                resolving = false
                pumpResolve()
            }
        }
    }

    /** Callers hold [lock]. */
    private fun record(kind: DiscoveredAdbService.Kind, info: NsdServiceInfo) {
        val name = info.serviceName ?: return
        val host = privateIpv4Of(info)
        val port = info.port
        val key = Key(kind, name)
        if (host == null || port !in 1..65535) {
            FlickLog.i("tvsetup", "browse resolved kind=${kind.name.lowercase()} usable=false")
            if (found.remove(key) != null) publish()
            return
        }
        val service = DiscoveredAdbService(kind, name, AdbEndpoint(host, port))
        if (found[key] == service) return
        FlickLog.i("tvsetup", "browse resolved kind=${kind.name.lowercase()} usable=true")
        found[key] = service
        publish()
    }

    private fun publish() {
        _services.value = found.values.sortedWith(compareBy({ it.kind }, { it.instanceName }))
    }

    @Suppress("DEPRECATION")
    private fun privateIpv4Of(info: NsdServiceInfo): String? {
        val candidates = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            info.hostAddresses
        } else {
            listOfNotNull(info.host)
        }
        return candidates.asSequence()
            .filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }
            .firstOrNull(PairLaunch::isCanonicalIpv4)
    }

    /** Subscribes where the platform ships it; false sends the service to a legacy resolve. Callers hold [lock]. */
    private fun monitor(kind: DiscoveredAdbService.Kind, name: String, info: NsdServiceInfo, gen: Long): Boolean {
        if (!monitorsAvailable()) return false
        val key = Key(kind, name)
        if (monitors.containsKey(key)) return true
        if (monitors.size >= MAX_MONITORS) return false
        val callback = Monitor(kind, key, info, gen)
        monitors[key] = callback
        return runCatching { nsd.registerServiceInfoCallback(info, appContext.mainExecutor, callback) }
            .onFailure { monitors.remove(key) }
            .isSuccess
    }

    /** Callers hold [lock]. */
    private fun dropMonitor(key: Key) {
        if (!monitorsAvailable()) return
        val callback = monitors.remove(key) ?: return
        runCatching { nsd.unregisterServiceInfoCallback(callback) }
    }

    // The callback class ships in the Connectivity module, so API 34 alone does not prove it.
    private fun monitorsAvailable(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            SdkExtensions.getExtensionVersion(Build.VERSION_CODES.TIRAMISU) >= MONITOR_EXT

    @RequiresExtension(extension = Build.VERSION_CODES.TIRAMISU, version = MONITOR_EXT)
    private inner class Monitor(
        private val kind: DiscoveredAdbService.Kind,
        private val key: Key,
        private val info: NsdServiceInfo,
        private val gen: Long,
    ) : NsdManager.ServiceInfoCallback {
        private fun current() = gen == generation && monitors[key] === this

        override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {
            synchronized(lock) { if (current()) record(kind, serviceInfo) }
        }

        override fun onServiceLost() {
            synchronized(lock) { if (current() && found.remove(key) != null) publish() }
        }

        override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
            FlickLog.w("tvsetup", "monitor failed kind=${kind.name.lowercase()} code=$errorCode")
            synchronized(lock) {
                if (!current()) return
                monitors.remove(key)
                pending.addLast(kind to info)
                pumpResolve()
            }
        }

        override fun onServiceInfoCallbackUnregistered() {
            synchronized(lock) { if (monitors[key] === this) monitors.remove(key) }
        }
    }

    private companion object {
        const val PAIRING_TYPE = "_adb-tls-pairing._tcp."
        const val CONNECT_TYPE = "_adb-tls-connect._tcp."
        const val MONITOR_EXT = 7
        const val MAX_MONITORS = 8
        const val RESOLVE_ATTEMPTS = 6
        const val RESOLVE_BACKOFF_MS = 250L

        fun typeOf(kind: DiscoveredAdbService.Kind) = when (kind) {
            DiscoveredAdbService.Kind.PAIRING -> PAIRING_TYPE
            DiscoveredAdbService.Kind.CONNECT -> CONNECT_TYPE
        }

        fun matchOf(kind: DiscoveredAdbService.Kind) = typeOf(kind).removeSuffix(".")
    }
}
