package com.flick.sender.logs.upload

import org.json.JSONObject
import java.io.IOException
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/** One HTTP request, so the GitHub calls can be checked without a network. */
internal class HttpRequest(val method: String, val url: String, val headers: List<Pair<String, String>>, val body: String?)

/** [headers] keys are lower case. */
internal class HttpReply(val status: Int, val headers: Map<String, String>, val body: String)

internal fun interface HttpTransport {
    /** Throws [IOException] when no answer came. */
    suspend fun send(request: HttpRequest): HttpReply
}

/** `owner/name` of a GitHub repository. */
internal data class RepoName(val owner: String, val name: String) {
    override fun toString() = "$owner/$name"

    companion object {
        private val OWNER = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,38})")
        private val NAME = Regex("[A-Za-z0-9._-]{1,100}")

        /** Also takes a pasted `https://github.com/owner/name(.git)`. */
        fun parse(raw: String): RepoName? {
            var text = raw.trim()
            for (prefix in listOf("https://github.com/", "http://github.com/", "github.com/")) {
                if (text.startsWith(prefix, ignoreCase = true)) text = text.substring(prefix.length)
            }
            text = text.removeSuffix("/").removeSuffix(".git")
            val parts = text.split('/')
            if (parts.size != 2) return null
            val (owner, name) = parts
            if (!OWNER.matches(owner) || !NAME.matches(name) || name == "." || name == "..") return null
            return RepoName(owner, name)
        }
    }
}

/** A pasted token, accepted only in the shape GitHub issues one. */
internal object TokenShape {
    fun clean(raw: String): String? = raw.trim().takeIf { it.length in 20..255 && it.all { c -> c in '!'..'~' } }
}

internal sealed interface RepoCheck {
    data object Private : RepoCheck
    data object Public : RepoCheck
    data object TokenRefused : RepoCheck
    data object NotVisible : RepoCheck
    data object Unreachable : RepoCheck
    data object RateLimited : RepoCheck
    /** A 3xx: renamed or moved; never followed. */
    data object Moved : RepoCheck
    data class Other(val status: Int) : RepoCheck
}

internal enum class PutOutcome {
    DELIVERED,
    ALREADY_THERE,
    TOKEN_REFUSED,
    REPO_NOT_FOUND,
    RATE_LIMITED,
    /** A 403 that is not rate limiting: this token cannot write to the repository. */
    NO_PERMISSION,
    /** A 3xx: the repository was renamed or moved. */
    MOVED,
    CONFLICT,
    SERVER,
    NETWORK,
    REJECTED,
}

/** An answer and what GitHub said of the token's expiry; null [expiry] when no GitHub answer carried one either way. */
internal class GitHubAnswer<T>(val outcome: T, val status: Int, val expiry: TokenExpiry?)

/** The two GitHub calls (log-upload contract §4, §7). The token goes only into the Authorization header. */
internal class GitHubApi(
    private val transport: HttpTransport,
    private val userAgent: String,
    private val baseUrl: String = BASE_URL,
) {
    suspend fun checkRepo(repo: RepoName, token: String): GitHubAnswer<RepoCheck> {
        val reply = try {
            transport.send(HttpRequest("GET", "$baseUrl/repos/${repo.owner}/${repo.name}", headers(token), null))
        } catch (_: IOException) {
            return GitHubAnswer(RepoCheck.Unreachable, 0, null)
        }
        val check = when (reply.status) {
            200 -> when (runCatching { JSONObject(reply.body).optBoolean("private", false) }.getOrNull()) {
                true -> RepoCheck.Private
                false -> RepoCheck.Public
                null -> RepoCheck.Other(200)
            }
            401 -> RepoCheck.TokenRefused
            404 -> RepoCheck.NotVisible
            in 300..399 -> RepoCheck.Moved
            403, 429 -> if (rateLimited(reply)) RepoCheck.RateLimited else RepoCheck.Other(reply.status)
            else -> if (reply.status >= 500) RepoCheck.Unreachable else RepoCheck.Other(reply.status)
        }
        return GitHubAnswer(check, reply.status, expiryOf(reply))
    }

    /** PUT of one outbox file at `logs/<yyyy>/<MM>/<dd>/<file>`. */
    suspend fun put(repo: RepoName, path: String, message: String, base64: String, token: String): GitHubAnswer<PutOutcome> {
        val body = "{\"message\":${JSONObject.quote(message)},\"content\":\"$base64\"}"
        val reply = try {
            transport.send(HttpRequest("PUT", "$baseUrl/repos/${repo.owner}/${repo.name}/contents/$path", headers(token), body))
        } catch (_: IOException) {
            return GitHubAnswer(PutOutcome.NETWORK, 0, null)
        }
        return GitHubAnswer(outcome(reply), reply.status, expiryOf(reply))
    }

    private fun headers(token: String) = listOf(
        "Authorization" to "Bearer $token",
        "Accept" to "application/vnd.github+json",
        "X-GitHub-Api-Version" to API_VERSION,
        "User-Agent" to userAgent,
    )

    companion object {
        const val BASE_URL = "https://api.github.com"
        const val API_VERSION = "2022-11-28"
        const val EXPIRY_HEADER = "github-authentication-token-expiration"

        fun outcome(reply: HttpReply): PutOutcome = when (val status = reply.status) {
            200, 201 -> PutOutcome.DELIVERED
            401 -> PutOutcome.TOKEN_REFUSED
            404 -> PutOutcome.REPO_NOT_FOUND
            409 -> PutOutcome.CONFLICT
            422 -> if (alreadyExists(message(reply))) PutOutcome.ALREADY_THERE else PutOutcome.REJECTED
            403 -> if (rateLimited(reply)) PutOutcome.RATE_LIMITED else PutOutcome.NO_PERMISSION
            429 -> PutOutcome.RATE_LIMITED
            in 300..399 -> PutOutcome.MOVED
            else -> if (status >= 500) PutOutcome.SERVER else PutOutcome.REJECTED
        }

        private fun message(reply: HttpReply): String =
            runCatching { JSONObject(reply.body).optString("message", "") }.getOrDefault(reply.body)

        /** GitHub answers a PUT to an existing path without a `sha` with `"sha" wasn't supplied`. */
        fun alreadyExists(message: String): Boolean {
            val text = message.lowercase(Locale.ROOT)
            return ("sha" in text && "supplied" in text) || "already exists" in text
        }

        fun rateLimited(reply: HttpReply): Boolean =
            reply.headers["x-ratelimit-remaining"] == "0" || reply.headers.containsKey("retry-after") ||
                "rate limit" in message(reply).lowercase(Locale.ROOT)

        /** Absent on a GitHub answer means the token never expires; a 5xx may come from anything in between. */
        fun expiryOf(reply: HttpReply): TokenExpiry? {
            if (reply.status !in 200..499 || reply.status == 401) return null
            val raw = reply.headers[EXPIRY_HEADER] ?: return TokenExpiry.None
            return parseExpiry(raw)?.let { TokenExpiry.At(it) } ?: TokenExpiry.Unknown
        }

        private val EXPIRY = Regex("""(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2})\s*(UTC|GMT|Z|[+-]\d{2}:?\d{2})?""")
        private val LOCAL: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US)

        /** `2027-12-28 19:00:00 UTC`, or with a numeric offset. */
        fun parseExpiry(raw: String): Long? {
            val match = EXPIRY.matchEntire(raw.trim()) ?: return null
            val local = runCatching { LocalDateTime.parse(match.groupValues[1], LOCAL) }.getOrNull() ?: return null
            val zone = match.groupValues[2]
            val offset = when {
                zone.isEmpty() || zone == "UTC" || zone == "GMT" || zone == "Z" -> ZoneOffset.UTC
                else -> runCatching {
                    ZoneOffset.of(if (zone.length == 5) zone.substring(0, 3) + ":" + zone.substring(3) else zone)
                }.getOrNull() ?: return null
            }
            return local.toInstant(offset).toEpochMilli()
        }

        /** `logs/<yyyy>/<MM>/<dd>/<file>`, by the batch's UTC date. */
        fun path(file: OutboxFile): String {
            val day = file.batch.substring(0, 8)
            return "logs/${day.substring(0, 4)}/${day.substring(4, 6)}/${day.substring(6, 8)}/${file.name}"
        }

        fun message(file: OutboxFile) = "Flick logs ${file.batch} part ${file.part}/${file.parts}"
    }
}
