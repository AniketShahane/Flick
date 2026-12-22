package com.flick.sender.net

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.flick.sender.media.FilmArt
import com.flick.sender.media.FilmPosterPolicy
import com.flick.sender.media.FilmPosterQuery
import com.flick.sender.util.FlickLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Film art from TMDB — poster, backdrop and title logo — looked up once per title and
 * remembered across launches.
 *
 * A hit is kept for good: a film's poster path does not change under it. A miss is kept for
 * a week so a home video is not asked about on every scroll. A failure — no network, a
 * refusal, a timeout — is never written down, so the next launch on a better link tries
 * again; within this process it backs off instead of asking on every tile that binds, until a
 * network arrives and [retries] moves.
 */
object FilmPosters {
    private val key = ApiKeys.tmdb

    /** No key is the normal state of a clone, and every tile then keeps its own frame. */
    val available: Boolean get() = key.isNotEmpty()

    private const val PREFS = "flick_film_posters"
    private const val MISS = ""
    private const val KIND_TV = "tv"
    private const val KIND_MOVIE = "movie"
    private const val MISS_TTL_MS = 7L * 24 * 60 * 60 * 1000
    const val FAILURE_BACKOFF_MS = 10L * 60 * 1000
    private const val TIMEOUT_MS = 8_000

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // A grid binding a screenful of tiles at once must not open a screenful of sockets.
    private val gate = Semaphore(4)
    private val inFlight = ConcurrentHashMap<String, Deferred<FilmArt?>>()
    private val failedUntil = ConcurrentHashMap<String, Long>()

    @Volatile private var prefs: SharedPreferences? = null

    @Volatile private var keyRejected = false

    /**
     * Whether [query]'s last lookup failed and has not been answered since, so a null from
     * [art] is "could not ask" rather than "TMDB has nothing". A refused key is not one: asking
     * again changes nothing.
     */
    fun lookupFailed(query: FilmPosterQuery): Boolean = !keyRejected && failedUntil.containsKey(query.cacheKey)

    private val _retries = MutableStateFlow(0)

    /** Moves when a network arrives after a lookup failed: what failed is worth asking again. */
    val retries: StateFlow<Int> = _retries.asStateFlow()

    private val watchingNetwork = AtomicBoolean(false)

    private val pruned = AtomicBoolean(false)

    // Set when a metered link held the image prefetch back, so only then does an unmetered
    // arrival move [unmeteredArrivals].
    private val imagesDeferred = AtomicBoolean(false)

    private val _unmeteredArrivals = MutableStateFlow(0)

    /** Moves when an unmetered link arrives after a metered one held the image prefetch back. */
    val unmeteredArrivals: StateFlow<Int> = _unmeteredArrivals.asStateFlow()

    private val _arrivals = MutableStateFlow(0)

    /** Moves whenever a lookup writes art down, so a reader of [cached] knows to read again. */
    val arrivals: StateFlow<Int> = _arrivals.asStateFlow()

    /**
     * Starts the cache file loading on the platform's own loader thread, so the first tile's
     * [cached] read in composition finds it parsed instead of blocking the main thread on the
     * XML; then, once per process and off the main thread, drops the entries older art rules
     * wrote. Nothing reads those again, and every write rewrites the whole file with them in it.
     */
    fun warm(context: Context) {
        if (!available) return
        val appContext = context.applicationContext
        prefs(appContext)
        if (!pruned.compareAndSet(false, true)) return
        scope.launch {
            runCatching {
                val prefs = prefs(appContext)
                val retired = FilmPosterPolicy.retiredCacheKeys(prefs.all.keys)
                if (retired.isNotEmpty()) {
                    val editor = prefs.edit()
                    retired.forEach { editor.remove(it) }
                    editor.apply()
                    FlickLog.d("posters", "pruned retired=${retired.size}")
                }
            }.onFailure { FlickLog.d("posters", "prune failed ${it.javaClass.simpleName}") }
        }
    }

    /**
     * Whether the image prefetch should hold back for now: the default network is one the
     * user pays for by the byte. When it does, the watch is armed so an unmetered arrival
     * moves [unmeteredArrivals]. Lookups and on-screen loads are not asked this — a few
     * kilobytes of JSON, and images the user is looking at.
     */
    fun deferImagePrefetch(context: Context): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
        // The same reading the watch makes, so the two never disagree about one network, but
        // for a VPN over free Wi-Fi, which never defers and so never arms it. No network at
        // all is not metered: nothing will be fetched, and the failure path watches.
        val metered = runCatching {
            manager.getNetworkCapabilities(manager.activeNetwork)?.let { !it.unmetered() && !it.vpnOverFreeWifi(manager) } == true
        }.getOrDefault(false)
        if (!metered) return false
        imagesDeferred.set(true)
        watchNetwork(context)
        return true
    }

    /**
     * What is already known, without touching the network: a tile that has its art from
     * last time draws it on its first frame rather than flashing the still first.
     */
    fun cached(context: Context, query: FilmPosterQuery): FilmArt? =
        readEntry(context, query)?.art

    /** The art for [query], or null when TMDB has none this app believes. */
    suspend fun art(context: Context, query: FilmPosterQuery): FilmArt? {
        if (!available || keyRejected) return null
        readEntry(context, query)?.let { entry ->
            val fresh = entry.art != null || System.currentTimeMillis() - entry.atMs < MISS_TTL_MS
            if (fresh) return entry.art
        }
        if ((failedUntil[query.cacheKey] ?: 0L) > System.currentTimeMillis()) return null
        val appContext = context.applicationContext
        // Lazy, so the entry is in the map before the work that removes it can finish.
        val lookup = inFlight.computeIfAbsent(query.cacheKey) {
            scope.async(start = CoroutineStart.LAZY) { gate.withPermit { lookUp(appContext, query) } }
        }
        lookup.invokeOnCompletion { inFlight.remove(query.cacheKey, lookup) }
        lookup.start()
        return lookup.await()
    }

    private fun lookUp(context: Context, query: FilmPosterQuery): FilmArt? = try {
        val match = FilmPosterPolicy.findMatch(query, key, ::get)
        // The images call can fail on its own; the search's own art is still worth keeping,
        // so only a failed search is a failure.
        val art = match?.let { FilmPosterPolicy.pickArt(it, runCatching { get(FilmPosterPolicy.imagesUrl(it, key)) }.getOrNull()) }
            ?.takeUnless { it.isEmpty }
        writeEntry(context, query, art)
        failedUntil.remove(query.cacheKey)
        art
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        failed(context, query, e.message ?: e.javaClass.simpleName)
        null
    }

    /** The body of a 200, or an exception naming why not. */
    private fun get(url: String): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.setRequestProperty("Accept", "application/json")
            if (FilmPosterPolicy.isBearerToken(key)) {
                connection.setRequestProperty("Authorization", "Bearer $key")
            }
            return when (val status = connection.responseCode) {
                HttpURLConnection.HTTP_OK -> connection.inputStream.bufferedReader().use { it.readText() }
                HttpURLConnection.HTTP_UNAUTHORIZED -> {
                    // Every other title would be refused the same way; stop asking.
                    keyRejected = true
                    throw IllegalStateException("tmdb refused the key status=$status")
                }
                else -> throw IllegalStateException("status=$status")
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun failed(context: Context, query: FilmPosterQuery, why: String) {
        failedUntil[query.cacheKey] = System.currentTimeMillis() + FAILURE_BACKOFF_MS
        FlickLog.d("posters", "lookup failed $why")
        watchNetwork(context)
    }

    // Registered on the first failure, or the first prefetch a metered link held back, and kept
    // for the process: a phone that started offline would otherwise draw frames until the next
    // launch. Validated, not merely available: a retry before DNS answers fails again and backs
    // off for the full window.
    private fun watchNetwork(context: Context) {
        if (!watchingNetwork.compareAndSet(false, true)) return
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            @Volatile private var online = runCatching {
                manager.getNetworkCapabilities(manager.activeNetwork)?.validated() == true
            }.getOrDefault(false)

            @Volatile private var unmetered = runCatching {
                manager.getNetworkCapabilities(manager.activeNetwork)?.let { it.validated() && it.unmetered() } == true
            }.getOrDefault(false)

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                val now = capabilities.validated()
                val arrived = now && !online
                online = now
                val nowUnmetered = capabilities.unmetered()
                val cheap = FilmPosterPolicy.unmeteredArrived(unmetered, now, nowUnmetered)
                unmetered = now && nowUnmetered
                if (cheap && imagesDeferred.compareAndSet(true, false)) _unmeteredArrivals.update { it + 1 }
                if (!arrived || failedUntil.isEmpty()) return
                failedUntil.clear()
                _retries.update { it + 1 }
            }

            override fun onLost(network: Network) {
                online = false
                unmetered = false
            }
        }
        runCatching { manager.registerDefaultNetworkCallback(callback) }
            .onFailure { FlickLog.d("posters", "network watch unavailable ${it.javaClass.simpleName}") }
    }

    /**
     * A VPN reads as metered unless its app says otherwise, which most never do, so a phone
     * behind one at home looks to be paying by the byte. Its traffic rides the Wi-Fi beneath
     * it, so an unmetered, validated Wi-Fi network answers for it instead.
     */
    @Suppress("DEPRECATION")
    private fun NetworkCapabilities.vpnOverFreeWifi(manager: ConnectivityManager): Boolean =
        hasTransport(NetworkCapabilities.TRANSPORT_VPN) && manager.allNetworks.any { network ->
            manager.getNetworkCapabilities(network)?.let {
                it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    it.validated() && it.unmetered()
            } == true
        }

    private fun NetworkCapabilities.validated(): Boolean =
        hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)

    // The temporary form is a carrier's unmetered plan (API 30+); NOT_METERED alone is false
    // on those networks even though the user is not paying by the byte.
    private fun NetworkCapabilities.unmetered(): Boolean =
        hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ||
            (
                android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R &&
                    hasCapability(NetworkCapabilities.NET_CAPABILITY_TEMPORARILY_NOT_METERED)
                )

    private class Entry(val art: FilmArt?, val atMs: Long)

    // Stored as "<poster>|<backdrop>|<logo>|<epoch ms>|<tmdb id>|<tv or movie>", empty fields
    // for missing art and all three empty for a miss. The shorter forms written before the id
    // and the kind were kept still read, with neither: the query's own kind is then the
    // match's. Anything else, including the older two-field form, reads as unknown and is
    // looked up again.
    private fun readEntry(context: Context, query: FilmPosterQuery): Entry? {
        val fields = prefs(context).getString(query.cacheKey, null)?.split('|') ?: return null
        if (fields.size !in 4..6) return null
        val atMs = fields[3].toLongOrNull() ?: return null
        val art = FilmArt(
            poster = fields[0].takeIf { it != MISS },
            backdrop = fields[1].takeIf { it != MISS },
            logo = fields[2].takeIf { it != MISS },
            tmdbId = fields.getOrNull(4)?.toLongOrNull()?.takeIf { it > 0L },
            show = when (fields.getOrNull(5)) {
                KIND_TV -> true
                KIND_MOVIE -> false
                else -> null
            },
        )
        return Entry(art.takeUnless { it.isEmpty }, atMs)
    }

    private fun writeEntry(context: Context, query: FilmPosterQuery, art: FilmArt?) {
        val value = listOf(art?.poster, art?.backdrop, art?.logo).joinToString("|") { it ?: MISS }
        val kind = when (art?.show) {
            true -> KIND_TV
            false -> KIND_MOVIE
            null -> ""
        }
        prefs(context).edit()
            .putString(query.cacheKey, "$value|${System.currentTimeMillis()}|${art?.tmdbId ?: ""}|$kind")
            .apply()
        if (art != null) _arrivals.update { it + 1 }
    }

    private fun prefs(context: Context): SharedPreferences =
        prefs ?: context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .also { prefs = it }
}
