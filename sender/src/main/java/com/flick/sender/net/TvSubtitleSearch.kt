package com.flick.sender.net

import com.flick.sender.media.MovieHash
import com.flick.sender.media.VideoNames
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/** Every `status` the TV subtitle routes answer (docs/design/tv-subtitle-search.md §3). */
enum class TvSubtitleStatus(val wire: String) {
    OK("ok"),
    ATTACHED("attached"),
    NO_KEY("no_key"),
    OFFLINE("offline"),
    BAD_KEY("bad_key"),
    RATE("rate"),
    QUOTA("quota"),
    LINK("link"),
    TOO_LARGE("too_large"),
    NOT_SAVED("not_saved"),
    UNREADABLE("unreadable"),
    UNKNOWN_ID("unknown_id"),
    BUSY("busy"),
    STALE("stale"),
    UNAVAILABLE("unavailable"),
    ;

    companion object {
        /** A search that ended in [outcome]; [OK] for any result list, empty included. */
        fun of(outcome: SubtitleSearchOutcome): TvSubtitleStatus = when (outcome) {
            is SubtitleSearchOutcome.Found -> OK
            SubtitleSearchOutcome.NoKey -> NO_KEY
            SubtitleSearchOutcome.Offline -> OFFLINE
            SubtitleSearchOutcome.BadKey -> BAD_KEY
            SubtitleSearchOutcome.RateLimited -> RATE
            SubtitleSearchOutcome.Unavailable -> UNAVAILABLE
        }

        /** A download that ended in [outcome]. [ATTACHED] still depends on the adoption after it. */
        fun of(outcome: SubtitleFetchOutcome): TvSubtitleStatus = when (outcome) {
            is SubtitleFetchOutcome.Ready -> ATTACHED
            SubtitleFetchOutcome.NoKey -> NO_KEY
            SubtitleFetchOutcome.Offline -> OFFLINE
            SubtitleFetchOutcome.BadKey -> BAD_KEY
            SubtitleFetchOutcome.RateLimited -> RATE
            SubtitleFetchOutcome.QuotaSpent -> QUOTA
            SubtitleFetchOutcome.LinkRejected -> LINK
            SubtitleFetchOutcome.TooLarge -> TOO_LARGE
            SubtitleFetchOutcome.NotSaved -> NOT_SAVED
            SubtitleFetchOutcome.Unreadable -> UNREADABLE
            SubtitleFetchOutcome.Unavailable -> UNAVAILABLE
        }
    }
}

/** One language the phone can search, as the `languages` list names it. */
data class TvSubtitleLanguage(val code: String, val name: String)

/**
 * The JSON bodies of the TV subtitle routes, exactly the contract's field sets
 * (tv-subtitle-search.md §3). Pure so the shapes are testable on a plain JVM.
 */
object TvSubtitleWire {
    const val VERSION = 1
    const val MAX_RESULTS = 30
    const val MAX_BODY_BYTES = 64 * 1024
    const val NAME_MAX = 200
    const val WORK_MAX = 200

    fun failure(status: TvSubtitleStatus): String = envelope(status).toString()

    fun attached(label: String?, left: Int?): String {
        val body = envelope(TvSubtitleStatus.ATTACHED)
        ControlProtocolV2.normalizedLabel(label, NAME_MAX)?.let { body.put("label", it) }
        left?.takeIf { it >= 0 }?.let { body.put("left", it) }
        return body.toString()
    }

    /**
     * [query] is omitted when null. Results past [MAX_RESULTS] are dropped, and so are
     * trailing ones for as long as the body would pass [MAX_BODY_BYTES]: the TV refuses
     * a larger body whole.
     */
    fun found(
        lang: String,
        query: String?,
        languages: List<TvSubtitleLanguage>,
        results: List<OnlineSubtitle>,
    ): String {
        val rows = results.take(MAX_RESULTS).mapNotNull { result(it, lang) }.toMutableList()
        while (true) {
            val body = envelope(TvSubtitleStatus.OK)
                .put("lang", lang)
                .apply { query?.let { put("query", it) } }
                .put(
                    "languages",
                    JSONArray().apply {
                        languages.forEach { put(JSONObject().put("code", it.code).put("name", it.name)) }
                    },
                )
                .put("results", JSONArray().apply { rows.forEach(::put) })
                .toString()
            if (rows.isEmpty() || body.toByteArray(Charsets.UTF_8).size <= MAX_BODY_BYTES) return body
            rows.removeAt(rows.lastIndex)
        }
    }

    private fun result(subtitle: OnlineSubtitle, searched: String): JSONObject? {
        val name = ControlProtocolV2.normalizedLabel(subtitle.fileName, NAME_MAX) ?: return null
        val row = JSONObject()
            .put("id", subtitle.fileId.toString())
            .put("name", name)
            // A search is bound to one language, so a row the API left untagged is in it.
            .put("lang", subtitle.language?.takeIf { it.isNotBlank() } ?: searched)
            .put("match", subtitle.hashMatch)
            .put("trusted", subtitle.trusted)
            .put("sdh", subtitle.hearingImpaired)
            .put("machine", subtitle.machineTranslated || subtitle.aiTranslated)
            .put("forced", subtitle.foreignPartsOnly)
            .put("downloads", subtitle.downloads.coerceAtLeast(0))
        // The same work the phone sheet's row names.
        val work = subtitle.featureParentTitle ?: subtitle.featureTitle ?: subtitle.featureName
        ControlProtocolV2.normalizedLabel(work, WORK_MAX)?.let { row.put("work", it) }
        subtitle.featureYear?.let { row.put("year", it) }
        subtitle.season?.let { row.put("season", it) }
        subtitle.episode?.let { row.put("episode", it) }
        return row
    }

    private fun envelope(status: TvSubtitleStatus): JSONObject =
        JSONObject().put("v", VERSION).put("status", status.wire)
}

/**
 * The cast a TV request is answered for, read from the coordinator. [token] is the video
 * token its media URL carries and [servedKey] the served file's uri string.
 */
data class TvSubtitleCast(
    val castId: String,
    val token: String,
    val servedKey: String,
    val name: String,
    val sizeBytes: Long,
)

/** What one search asks the OpenSubtitles client for. */
data class TvSubtitleQuery(
    val query: String,
    val year: Int?,
    val season: Int?,
    val episode: Int?,
    val fingerprint: MovieHash.Fingerprint?,
    val language: OpenSubtitlesLanguage,
)

/** A download's end: a file [F] ready to adopt, or the status to answer. */
sealed interface TvSubtitleDownload<out F> {
    data class Ready<F>(val file: F, val language: String?, val left: Int?) : TvSubtitleDownload<F>
    data class Failed(val status: TvSubtitleStatus) : TvSubtitleDownload<Nothing>
}

/**
 * Everything the broker needs from the app, so it runs on a plain JVM. [F] is the file a
 * download produced; in the app it is the client's [SubtitleFetchOutcome.Ready].
 */
interface TvSubtitlePort<F> {
    /** The coordinator's current cast, read on its thread; null when nothing is being served. */
    suspend fun currentCast(): TvSubtitleCast?
    suspend fun fingerprint(cast: TvSubtitleCast): MovieHash.Fingerprint?
    suspend fun search(query: TvSubtitleQuery): SubtitleSearchOutcome
    suspend fun download(subtitle: OnlineSubtitle): TvSubtitleDownload<F>

    /**
     * Adopts [file] through the phone sheet's own path, only while [cast] is still the
     * coordinator's current cast and its item is the file it serves. False otherwise.
     */
    suspend fun attach(cast: TvSubtitleCast, file: F): Boolean

    /** Every language the phone searches, in its own order. */
    fun languages(): List<TvSubtitleLanguage>

    /** Drops the OpenSubtitles client; the next call makes a new one. */
    fun release()
}

/**
 * Finds and downloads OpenSubtitles subtitles for the TV (tv-subtitle-search.md). Owned by
 * the cast coordinator; the media server calls [search] and [fetch] only after its Host pin
 * and token check passed, with the token that passed.
 */
class TvSubtitleBroker<F>(
    private val port: TvSubtitlePort<F>,
    private val clockMs: () -> Long,
    private val log: (String) -> Unit,
    private val boundMs: Long = BOUND_MS,
) {
    private val lock = Any()
    private var memoryCastId: String? = null
    private val memory = ArrayDeque<Map<Long, OnlineSubtitle>>()
    private var fingerprintCastId: String? = null
    private var fingerprint: MovieHash.Fingerprint? = null
    private val fingerprintMutex = Mutex()
    private var searches = 0
    private val flights = HashMap<String, Flight>()
    private val fetching = AtomicBoolean(false)

    /**
     * The newest search for a token wins: an older one still running for it is cancelled
     * and answers [TvSubtitleStatus.UNAVAILABLE] to a TV that has already hung up on it,
     * since the server does not cancel a handler whose client went away.
     */
    suspend fun search(token: String, servedKey: String, lang: String?): String {
        val startedMs = clockMs()
        val language = OpenSubtitlesSearchPolicy.resolveLanguage(lang)
        var results = 0
        val body: Pair<TvSubtitleStatus, String> = coroutineScope {
            val work = async(start = CoroutineStart.LAZY) {
                val flight = flightOf(coroutineContext.job)
                withTimeoutOrNull(boundMs) {
                    runSearch(token, servedKey, language, flight) { results = it }
                } ?: (TvSubtitleStatus.UNAVAILABLE to TvSubtitleWire.failure(TvSubtitleStatus.UNAVAILABLE))
            }
            val flight = board(token, work)
                ?: return@coroutineScope TvSubtitleStatus.BUSY to TvSubtitleWire.failure(TvSubtitleStatus.BUSY)
            try {
                work.await()
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                TvSubtitleStatus.UNAVAILABLE to TvSubtitleWire.failure(TvSubtitleStatus.UNAVAILABLE)
            } finally {
                land(token, flight)
            }
        }
        log("tvsubs search status=${body.first.wire} lang=${language.code} results=$results ms=${clockMs() - startedMs}")
        return body.second
    }

    suspend fun fetch(token: String, servedKey: String, id: String?): String {
        val startedMs = clockMs()
        val status = withTimeoutOrNull(boundMs) { runFetch(token, servedKey, id) }
            ?: Answer(TvSubtitleStatus.UNAVAILABLE)
        log("tvsubs fetch status=${status.status.wire} ms=${clockMs() - startedMs}")
        return status.body
    }

    /** The cast [castId] is over: its results, its hash and the client go with it. */
    fun onCastEnded(castId: String) {
        synchronized(lock) {
            if (memoryCastId == castId) {
                memoryCastId = null
                memory.clear()
            }
            if (fingerprintCastId == castId) {
                fingerprintCastId = null
                fingerprint = null
            }
        }
        port.release()
    }

    private suspend fun runSearch(
        token: String,
        servedKey: String,
        language: OpenSubtitlesLanguage,
        flight: Flight?,
        onResults: (Int) -> Unit,
    ): Pair<TvSubtitleStatus, String> {
        val cast = currentFor(token, servedKey)
            ?: return TvSubtitleStatus.STALE to TvSubtitleWire.failure(TvSubtitleStatus.STALE)
        val parsed = VideoNames.parse(cast.name)
        val outcome = port.search(
            TvSubtitleQuery(
                query = parsed.searchQuery,
                year = parsed.year,
                season = parsed.season,
                episode = parsed.episode,
                fingerprint = fingerprintFor(cast),
                language = language,
            ),
        )
        val status = TvSubtitleStatus.of(outcome)
        if (outcome !is SubtitleSearchOutcome.Found) return status to TvSubtitleWire.failure(status)
        // Results are remembered only for the cast they were found for.
        if (currentFor(token, servedKey)?.castId != cast.castId) {
            return TvSubtitleStatus.STALE to TvSubtitleWire.failure(TvSubtitleStatus.STALE)
        }
        if (!remember(token, flight, cast.castId, outcome.results)) {
            return TvSubtitleStatus.UNAVAILABLE to TvSubtitleWire.failure(TvSubtitleStatus.UNAVAILABLE)
        }
        val term = OpenSubtitlesSearchPolicy.textQuery(parsed.searchQuery)
        val query = term.value?.takeIf { OpenSubtitlesSearchPolicy.shouldRunTextFallback(outcome.results, term) }
        val shown = outcome.results.take(TvSubtitleWire.MAX_RESULTS)
        onResults(shown.size)
        return status to TvSubtitleWire.found(language.code, query, port.languages(), shown)
    }

    private suspend fun runFetch(token: String, servedKey: String, id: String?): Answer {
        val fileId = parseId(id) ?: return Answer(TvSubtitleStatus.UNKNOWN_ID)
        val cast = currentFor(token, servedKey) ?: return Answer(TvSubtitleStatus.STALE)
        val subtitle = recalled(cast.castId, fileId) ?: return Answer(TvSubtitleStatus.UNKNOWN_ID)
        // One download at a time process-wide: each counts against the shared daily allowance.
        if (!fetching.compareAndSet(false, true)) return Answer(TvSubtitleStatus.BUSY)
        try {
            val ready = when (val downloaded = port.download(subtitle)) {
                is TvSubtitleDownload.Failed -> return Answer(downloaded.status)
                is TvSubtitleDownload.Ready -> downloaded
            }
            // Past this point the file has been paid for; an adoption is never cut in half.
            val attached = withContext(NonCancellable) { port.attach(cast, ready.file) }
            if (!attached) return Answer(TvSubtitleStatus.STALE)
            val label = OpenSubtitlesSearchPolicy.languageOfCode(ready.language)
                ?.let { language -> port.languages().getOrNull(language.ordinal)?.name }
            return Answer(TvSubtitleStatus.ATTACHED, TvSubtitleWire.attached(label, ready.left))
        } finally {
            fetching.set(false)
        }
    }

    private suspend fun currentFor(token: String, servedKey: String): TvSubtitleCast? {
        val cast = port.currentCast() ?: return null
        if (!MessageDigest.isEqual(cast.token.toByteArray(), token.toByteArray())) return null
        if (cast.servedKey != servedKey) return null
        return cast
    }

    private suspend fun fingerprintFor(cast: TvSubtitleCast): MovieHash.Fingerprint? =
        fingerprintMutex.withLock {
            synchronized(lock) {
                if (fingerprintCastId == cast.castId) return@withLock fingerprint
            }
            val computed = port.fingerprint(cast)
            synchronized(lock) {
                fingerprintCastId = cast.castId
                fingerprint = computed
            }
            computed
        }

    /** False, remembering nothing, when [flight] was superseded: its TV is no longer listening. */
    private fun remember(token: String, flight: Flight?, castId: String, results: List<OnlineSubtitle>): Boolean =
        synchronized(lock) {
            if (flight == null || flights[token] !== flight) return false
            if (memoryCastId != castId) {
                memoryCastId = castId
                memory.clear()
            }
            memory.addLast(results.take(TvSubtitleWire.MAX_RESULTS).associateBy { it.fileId })
            while (memory.size > REMEMBERED_SEARCHES) memory.removeFirst()
            true
        }

    /**
     * Registers [work] as [token]'s newest search, cancelling the one it supersedes and
     * handing over that one's slot. Null, with [work] cancelled, when every slot is taken
     * by another token's search.
     */
    private fun board(token: String, work: Job): Flight? {
        val superseded: Flight?
        val flight = synchronized(lock) {
            superseded = flights.remove(token)
            if (superseded != null && superseded.holdsSlot) {
                superseded.holdsSlot = false
                searches--
            }
            if (searches >= MAX_SEARCHES) {
                null
            } else {
                searches++
                Flight(work).also { flights[token] = it }
            }
        }
        superseded?.work?.cancel()
        if (flight == null) work.cancel()
        return flight
    }

    private fun land(token: String, flight: Flight) = synchronized(lock) {
        if (flights[token] === flight) flights.remove(token)
        if (flight.holdsSlot) {
            flight.holdsSlot = false
            searches--
        }
    }

    private fun flightOf(work: Job): Flight? = synchronized(lock) {
        flights.values.firstOrNull { it.work === work }
    }

    /** One search's claim on a slot; fields guarded by the broker's lock. */
    private class Flight(val work: Job) {
        var holdsSlot = true
    }

    private fun recalled(castId: String, fileId: Long): OnlineSubtitle? = synchronized(lock) {
        if (memoryCastId != castId) return null
        memory.asReversed().firstNotNullOfOrNull { it[fileId] }
    }

    private class Answer(val status: TvSubtitleStatus, val body: String = TvSubtitleWire.failure(status))

    companion object {
        const val BOUND_MS = 40_000L
        const val MAX_SEARCHES = 2
        const val REMEMBERED_SEARCHES = 4

        /** A decimal `fileId`: digits only, positive, within a Long. */
        fun parseId(id: String?): Long? {
            if (id == null || id.isEmpty() || id.length > 19 || !id.all { it in '0'..'9' }) return null
            return id.toLongOrNull()?.takeIf { it > 0L }
        }
    }
}
