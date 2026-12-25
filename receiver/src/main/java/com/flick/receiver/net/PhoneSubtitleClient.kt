package com.flick.receiver.net

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/** One language the phone can search, in the phone's order (tv-subtitle-search.md §3). */
data class OnlineSubtitleLanguage(val code: String, val name: String)

/** One search result, exactly as the phone ranked and described it. */
data class OnlineSubtitleResult(
    /** The decimal OpenSubtitles fileId; the only thing the TV ever sends back. */
    val id: String,
    val name: String,
    val lang: String?,
    val match: Boolean,
    val trusted: Boolean,
    val sdh: Boolean,
    val machine: Boolean,
    val forced: Boolean,
    val downloads: Long?,
    val work: String?,
    val year: Int?,
    val season: Int?,
    val episode: Int?,
)

/**
 * Every way a search or a fetch can end without results. The phone's own codes map
 * one to one; [PhoneTooOld] and [Unreachable] are the TV's reading of the transport.
 */
enum class OnlineSubtitleFailure(val wire: String?) {
    PhoneTooOld(null),
    Unreachable(null),
    NoKey("no_key"),
    Offline("offline"),
    BadKey("bad_key"),
    Rate("rate"),
    Quota("quota"),
    Link("link"),
    TooLarge("too_large"),
    NotSaved("not_saved"),
    Unreadable("unreadable"),
    UnknownId("unknown_id"),
    Busy("busy"),
    Stale("stale"),
    Unavailable("unavailable"),
    ;

    companion object {
        private val byWire = entries.filter { it.wire != null }.associateBy { it.wire }

        /** An unknown code is [Unavailable] (§3: tolerant of additions). */
        fun fromWire(status: String): OnlineSubtitleFailure = byWire[status] ?: Unavailable
    }
}

sealed interface PhoneSearchReply {
    data class Ok(
        /** The OpenSubtitles code the phone actually searched. */
        val lang: String,
        val query: String?,
        val languages: List<OnlineSubtitleLanguage>,
        val results: List<OnlineSubtitleResult>,
    ) : PhoneSearchReply

    data class Failed(val reason: OnlineSubtitleFailure) : PhoneSearchReply
}

sealed interface PhoneFetchReply {
    data class Attached(val label: String?, val left: Long?) : PhoneFetchReply
    data class Failed(val reason: OnlineSubtitleFailure) : PhoneFetchReply
}

/** The two phone routes, built only from a cast's canonical `/v/{token}` media URL. */
data class PhoneSubtitleRoutes(private val origin: String, private val token: String) {

    fun search(lang: String?): String {
        val tag = lang?.takeIf(::isLanguageTag)
        return "$origin/o/$token/search" + (tag?.let { "?lang=" + URLEncoder.encode(it, "UTF-8") } ?: "")
    }

    /** Null for an id that is not the decimal fileId the phone hands out. */
    fun fetch(id: String): String? = id.takeIf(::isFileId)?.let { "$origin/o/$token/fetch?id=$it" }

    companion object {
        private val MEDIA_PATH = Regex("^/v/([A-Za-z0-9_-]{22})$")
        private val LANGUAGE_TAG = Regex("^[A-Za-z0-9-]{1,35}$")
        private val FILE_ID = Regex("^[0-9]{1,18}$")

        fun isLanguageTag(value: String): Boolean = LANGUAGE_TAG.matches(value)
        fun isFileId(value: String): Boolean = FILE_ID.matches(value)

        /**
         * Re-checks the URL with the same guard `loadMedia` passed it through, its own
         * host as the pinned peer: the routes are derived from nothing else.
         */
        fun fromMediaUrl(mediaUrl: String?): PhoneSubtitleRoutes? {
            val raw = mediaUrl ?: return null
            val uri = runCatching { URI(raw) }.getOrNull() ?: return null
            val host = uri.host ?: return null
            if (!MediaUrlValidator.isValid(raw, host)) return null
            val token = MEDIA_PATH.find(uri.rawPath ?: return null)?.groupValues?.get(1) ?: return null
            return PhoneSubtitleRoutes("http://$host:8080", token)
        }
    }
}

/** What one HTTP exchange came to, before any JSON is read. */
sealed interface PhoneHttpOutcome {
    data class Answered(val status: Int, val body: ByteArray?) : PhoneHttpOutcome
    data object Unreachable : PhoneHttpOutcome
}

/** Pure readers for the two bodies (tv-subtitle-search.md §3). */
object PhoneSubtitleReplies {
    const val MAX_BODY_BYTES = 64 * 1024
    private const val MAX_RESULTS = 30
    private const val MAX_LANGUAGES = 400
    private const val MAX_NAME_CODE_POINTS = 200
    private const val MAX_LABEL_CODE_POINTS = 80

    fun search(outcome: PhoneHttpOutcome): PhoneSearchReply = when (val o = failureOf(outcome)) {
        is OutcomeRead.Failed -> PhoneSearchReply.Failed(o.reason)
        is OutcomeRead.Body -> parseSearch(o.bytes)
    }

    fun fetch(outcome: PhoneHttpOutcome): PhoneFetchReply = when (val o = failureOf(outcome)) {
        is OutcomeRead.Failed -> PhoneFetchReply.Failed(o.reason)
        is OutcomeRead.Body -> parseFetch(o.bytes)
    }

    fun parseSearch(bytes: ByteArray): PhoneSearchReply {
        val root = envelope(bytes) ?: return PhoneSearchReply.Failed(OnlineSubtitleFailure.Unavailable)
        val status = root.string("status")!!.value
        if (status != "ok") return PhoneSearchReply.Failed(failureStatus(status, "attached"))
        return runCatching { readOk(root) }.getOrNull()
            ?: PhoneSearchReply.Failed(OnlineSubtitleFailure.Unavailable)
    }

    fun parseFetch(bytes: ByteArray): PhoneFetchReply {
        val root = envelope(bytes) ?: return PhoneFetchReply.Failed(OnlineSubtitleFailure.Unavailable)
        val status = root.string("status")!!.value
        if (status != "attached") return PhoneFetchReply.Failed(failureStatus(status, "ok"))
        return runCatching {
            PhoneFetchReply.Attached(
                label = optionalString(root, "label")?.let { clean(it, MAX_LABEL_CODE_POINTS) }?.takeIf(String::isNotEmpty),
                left = optionalCount(root, "left"),
            )
        }.getOrNull() ?: PhoneFetchReply.Failed(OnlineSubtitleFailure.Unavailable)
    }

    private sealed interface OutcomeRead {
        data class Failed(val reason: OnlineSubtitleFailure) : OutcomeRead
        class Body(val bytes: ByteArray) : OutcomeRead
    }

    private fun failureOf(outcome: PhoneHttpOutcome): OutcomeRead = when (outcome) {
        PhoneHttpOutcome.Unreachable -> OutcomeRead.Failed(OnlineSubtitleFailure.Unreachable)
        is PhoneHttpOutcome.Answered -> when {
            // Byte-identical to any unknown path on a phone that predates the routes.
            outcome.status == 404 -> OutcomeRead.Failed(OnlineSubtitleFailure.PhoneTooOld)
            outcome.status != 200 || outcome.body == null -> OutcomeRead.Failed(OnlineSubtitleFailure.Unavailable)
            else -> OutcomeRead.Body(outcome.body)
        }
    }

    /** The other route's success code is no success here. */
    private fun failureStatus(status: String, otherRouteSuccess: String): OnlineSubtitleFailure =
        if (status == otherRouteSuccess) OnlineSubtitleFailure.Unavailable else OnlineSubtitleFailure.fromWire(status)

    /** A UTF-8 JSON object of at most [MAX_BODY_BYTES] carrying `v:1` and a string `status`. */
    private fun envelope(bytes: ByteArray): StrictJsonValue.Obj? {
        if (bytes.size > MAX_BODY_BYTES) return null
        val text = strictUtf8(bytes) ?: return null
        val root = StrictJson.objectOnly(text) ?: return null
        if (root.integer("v") != 1L) return null
        root.string("status") ?: return null
        return root
    }

    private fun strictUtf8(bytes: ByteArray): String? = try {
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: CharacterCodingException) {
        null
    }

    private fun readOk(root: StrictJsonValue.Obj): PhoneSearchReply.Ok {
        val lang = requiredString(root, "lang")
        val query = optionalString(root, "query")?.let { clean(it, MAX_NAME_CODE_POINTS) }?.takeIf(String::isNotEmpty)
        val languages = optionalArray(root, "languages").orEmpty().take(MAX_LANGUAGES).map { value ->
            val entry = value as? StrictJsonValue.Obj ?: throw IllegalArgumentException("language")
            OnlineSubtitleLanguage(
                code = requiredString(entry, "code").also { require(PhoneSubtitleRoutes.isLanguageTag(it)) },
                name = clean(requiredString(entry, "name"), MAX_LABEL_CODE_POINTS),
            )
        }
        val results = (optionalArray(root, "results") ?: throw IllegalArgumentException("results"))
            .take(MAX_RESULTS)
            .map { value -> readResult(value as? StrictJsonValue.Obj ?: throw IllegalArgumentException("result")) }
        return PhoneSearchReply.Ok(lang, query, languages, results)
    }

    private fun readResult(entry: StrictJsonValue.Obj): OnlineSubtitleResult {
        val id = requiredString(entry, "id")
        require(PhoneSubtitleRoutes.isFileId(id))
        val name = clean(requiredString(entry, "name"), MAX_NAME_CODE_POINTS)
        require(name.isNotEmpty())
        return OnlineSubtitleResult(
            id = id,
            name = name,
            lang = optionalString(entry, "lang"),
            match = optionalBool(entry, "match"),
            trusted = optionalBool(entry, "trusted"),
            sdh = optionalBool(entry, "sdh"),
            machine = optionalBool(entry, "machine"),
            forced = optionalBool(entry, "forced"),
            downloads = optionalCount(entry, "downloads"),
            work = optionalString(entry, "work")?.let { clean(it, MAX_NAME_CODE_POINTS) }?.takeIf(String::isNotEmpty),
            year = optionalSmall(entry, "year"),
            season = optionalSmall(entry, "season"),
            episode = optionalSmall(entry, "episode"),
        )
    }

    // A field that is absent or JSON null reads as unknown; any other wrong type
    // throws, which fails the whole body as `unavailable`.
    private fun present(obj: StrictJsonValue.Obj, name: String): StrictJsonValue? =
        obj.fields[name]?.takeIf { it != StrictJsonValue.Null }

    private fun requiredString(obj: StrictJsonValue.Obj, name: String): String =
        (present(obj, name) as? StrictJsonValue.Str)?.value ?: throw IllegalArgumentException(name)

    private fun optionalString(obj: StrictJsonValue.Obj, name: String): String? {
        val value = present(obj, name) ?: return null
        return (value as? StrictJsonValue.Str)?.value ?: throw IllegalArgumentException(name)
    }

    private fun optionalBool(obj: StrictJsonValue.Obj, name: String): Boolean {
        val value = present(obj, name) ?: return false
        return (value as? StrictJsonValue.Bool)?.value ?: throw IllegalArgumentException(name)
    }

    private fun optionalArray(obj: StrictJsonValue.Obj, name: String): List<StrictJsonValue>? {
        val value = present(obj, name) ?: return null
        return (value as? StrictJsonValue.Arr)?.values ?: throw IllegalArgumentException(name)
    }

    private fun optionalCount(obj: StrictJsonValue.Obj, name: String): Long? {
        if (present(obj, name) == null) return null
        val value = obj.integer(name) ?: throw IllegalArgumentException(name)
        require(value >= 0)
        return value
    }

    private fun optionalSmall(obj: StrictJsonValue.Obj, name: String): Int? {
        val value = optionalCount(obj, name) ?: return null
        require(value <= 100_000)
        return value.toInt()
    }

    /** Control characters become spaces and the text is cut to [maxCodePoints]. */
    private fun clean(value: String, maxCodePoints: Int): String {
        val out = StringBuilder()
        var count = 0
        var at = 0
        while (at < value.length && count < maxCodePoints) {
            val cp = value.codePointAt(at)
            if (Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT.toInt() && cp != 0x200D) {
                out.append(' ')
            } else {
                out.appendCodePoint(cp)
            }
            count++
            at += Character.charCount(cp)
        }
        return out.toString().trim()
    }
}

/**
 * The TV's side of the phone's two subtitle routes. Every URL comes from
 * [PhoneSubtitleRoutes.fromMediaUrl]; a media URL of any other shape asks nothing.
 */
class PhoneSubtitleClient(
    private val exchange: suspend (url: String, post: Boolean) -> PhoneHttpOutcome = { url, post ->
        PhoneSubtitleHttp.exchange(url, post)
    },
) {
    suspend fun search(mediaUrl: String, lang: String?): PhoneSearchReply {
        val routes = PhoneSubtitleRoutes.fromMediaUrl(mediaUrl)
            ?: return PhoneSearchReply.Failed(OnlineSubtitleFailure.Unavailable)
        return PhoneSubtitleReplies.search(exchange(routes.search(lang), false))
    }

    suspend fun fetch(mediaUrl: String, id: String): PhoneFetchReply {
        val url = PhoneSubtitleRoutes.fromMediaUrl(mediaUrl)?.fetch(id)
            ?: return PhoneFetchReply.Failed(OnlineSubtitleFailure.Unavailable)
        return PhoneSubtitleReplies.fetch(exchange(url, true))
    }
}

/** One bounded `HttpURLConnection` exchange with the media path's settings (§4). */
object PhoneSubtitleHttp {
    const val CONNECT_TIMEOUT_MS = 3_000
    const val READ_TIMEOUT_MS = 45_000

    /**
     * Read timeouts bound each read, not a body that drips: past this the
     * connection is cut. Above the phone's own 40 s handler bound.
     */
    const val TOTAL_DEADLINE_MS = 50_000L
    private const val USER_AGENT = "FlickReceiver/0.1 (Media3 direct-play)"

    suspend fun exchange(
        url: String,
        post: Boolean,
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
        totalDeadlineMs: Long = TOTAL_DEADLINE_MS,
    ): PhoneHttpOutcome {
        val parsed = runCatching { URL(url) }.getOrNull() ?: return PhoneHttpOutcome.Unreachable
        if (parsed.protocol != "http") return PhoneHttpOutcome.Unreachable
        return withTimeoutOrNull(totalDeadlineMs) {
            val connection = withContext(Dispatchers.IO) {
                runCatching { parsed.openConnection() as? HttpURLConnection }.getOrNull()
            } ?: return@withTimeoutOrNull PhoneHttpOutcome.Unreachable
            coroutineScope {
                // A blocked read ignores coroutine cancellation; cutting the socket is
                // what lets a superseded search or the deadline actually end it.
                val cutter = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() } finally { connection.disconnect() }
                }
                try {
                    withContext(Dispatchers.IO) { blockingExchange(connection, post, connectTimeoutMs, readTimeoutMs) }
                } finally {
                    cutter.cancel()
                }
            }
        } ?: PhoneHttpOutcome.Unreachable
    }

    private fun blockingExchange(
        connection: HttpURLConnection,
        post: Boolean,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): PhoneHttpOutcome = try {
        connection.instanceFollowRedirects = false
        connection.connectTimeout = connectTimeoutMs
        connection.readTimeout = readTimeoutMs
        connection.useCaches = false
        connection.setRequestProperty("User-Agent", USER_AGENT)
        connection.setRequestProperty("Accept", "application/json")
        if (post) {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(0)
            connection.outputStream.close()
        } else {
            connection.requestMethod = "GET"
        }
        val status = connection.responseCode
        if (status != 200) {
            PhoneHttpOutcome.Answered(status, null)
        } else if (connection.contentLengthLong > PhoneSubtitleReplies.MAX_BODY_BYTES) {
            PhoneHttpOutcome.Answered(status, ByteArray(PhoneSubtitleReplies.MAX_BODY_BYTES + 1))
        } else {
            PhoneHttpOutcome.Answered(status, connection.inputStream.use(::readCapped))
        }
    } catch (_: IOException) {
        PhoneHttpOutcome.Unreachable
    } catch (_: RuntimeException) {
        PhoneHttpOutcome.Unreachable
    } finally {
        connection.disconnect()
    }

    /** At most one byte past the cap, which is enough for the reader to refuse it. */
    private fun readCapped(input: InputStream): ByteArray {
        val limit = PhoneSubtitleReplies.MAX_BODY_BYTES + 1
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (out.size() < limit) {
            val read = input.read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (read < 0) break
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }
}
