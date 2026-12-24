package com.flick.sender.net

import org.json.JSONArray
import org.json.JSONObject

/** Pure strict schema validator shared by the Ktor boundary and JVM tests. */
object ControlFrameSchema {
    private val failureCodes = setOf(
        "update_required", "control_unreachable", "source_unavailable", "no_compatible_lan", "media_bind_failed",
        "host_mismatch", "media_unreachable", "sender_not_serving", "http_rejected", "tv_backgrounded",
        "malformed_media", "unsupported_container", "unsupported_video_format", "unsupported_video_codec",
        "unsupported_hdr_profile", "decoder_init", "startup_timeout", "control_disconnected", "active_cast_busy",
        "protocol_error", "unknown",
    )

    /**
     * Diagnostic reasons a receiver may attach to `denied`. Only `code` and
     * `expired` are code-derived, so the set stays non-enumerating: it gives no
     * guessing oracle to an attacker who can already see the close.
     */
    val deniedReasons = setOf("code", "expired", "surface", "locked", "busy", "storage", "proof", "unknown")

    fun preAuth(frame: Map<String, Any?>): Boolean = when (frame["t"]) {
        "negotiated" -> exact(frame, setOf("t", "v", "clientNonce", "serverNonce", "tvId", "cap")) &&
            version(frame) && id(frame["clientNonce"]) && id(frame["serverNonce"]) && id(frame["tvId"]) && caps(frame["cap"])
        "paired" -> endpoint(frame, setOf("t", "v", "key", "keyId", "tv", "tvId", "peerIp", "serverHost", "serverPort", "cap")) && key(frame["key"])
        "resumeChallenge" -> endpoint(frame, setOf("t", "v", "tv", "tvId", "keyId", "clientNonce", "serverNonce", "peerIp", "serverHost", "serverPort", "cap")) && id(frame["clientNonce"]) && id(frame["serverNonce"])
        "resumed" -> endpoint(frame, setOf("t", "v", "tv", "tvId", "keyId", "clientNonce", "serverNonce", "peerIp", "serverHost", "serverPort", "cap", "proof")) && id(frame["clientNonce"]) && id(frame["serverNonce"]) && key(frame["proof"])
        // Two exact field sets, never a permissive check: the 2-key form is what an
        // un-updated receiver emits, the 3-key form carries the diagnostic reason.
        "denied" -> version(frame) && (
            exact(frame, setOf("t", "v")) ||
                (exact(frame, setOf("t", "v", "reason")) && frame["reason"] in deniedReasons)
            )
        else -> false
    }

    /**
     * A parsed frame as the validators read it. An array becomes a list of its raw
     * elements — strings, numbers, or the `JSONObject`s of an `audioTracks` listing, which
     * [audioTracks] validates as they are.
     */
    fun fields(json: JSONObject): Map<String, Any?> = json.keys().asSequence().associateWith { key ->
        when (val value = json.get(key)) {
            is JSONArray -> List(value.length()) { index -> value.get(index) }
            else -> value
        }
    }

    fun event(frame: Map<String, Any?>): Boolean {
        if (!version(frame)) return false
        return when (frame["t"]) {
            "loadAccepted" -> exact(frame, setOf("t", "v", "castId")) && id(frame["castId"])
            "loadReady" -> exact(frame, setOf("t", "v", "castId", "probeLatencyMs", "startupMs")) && id(frame["castId"]) && millis(frame["probeLatencyMs"], 60_000) && millis(frame["startupMs"], 60_000)
            "loadFailed", "error" -> failure(frame)
            "state" -> exact(frame, setOf("t", "v", "castId", "posMs", "durationMs", "playing", "bufferedMs", "phase", "volume", "seq")) &&
                id(frame["castId"]) && millis(frame["posMs"], 604_800_000) && millis(frame["durationMs"], 604_800_000) && millis(frame["bufferedMs"], 604_800_000) &&
                frame["playing"] is Boolean && (frame["phase"] as? String) in setOf("buffering", "playing", "paused", "ended") && finiteIn(frame["volume"], 0.0, 1.0) && integer(frame["seq"], 0, Long.MAX_VALUE)
            // The receiver names a format it could not decode, never a value it read out
            // of the file's own metadata, so the bound is a codec mime and not a label.
            "audio_silent" -> exact(frame, setOf("t", "v", "castId", "mime")) && id(frame["castId"]) && ascii(frame["mime"], 64)
            "audioTracks" -> exact(frame, setOf("t", "v", "castId", "tracks")) && id(frame["castId"]) && audioTracks(frame["tracks"])
            "stopped" -> exact(frame, setOf("t", "v", "castId")) && id(frame["castId"])
            "commandRejected" -> exact(frame, setOf("t", "v", "castId", "command", "code")) && id(frame["castId"]) && ascii(frame["command"], 32) && ascii(frame["code"], 32)
            "pong" -> exact(frame, setOf("t", "v", "id")) && id(frame["id"])
            "busy" -> exact(frame, setOf("t", "v", "reason")) && frame["reason"] == "active_cast"
            else -> false
        }
    }

    /** Exactly the fields of one `audioTracks` entry; control-channel.md §7. */
    val audioTrackFields = setOf("index", "lang", "name", "mime", "ch", "ok", "sel")

    const val MAX_AUDIO_TRACKS = 16
    const val MAX_AUDIO_TRACK_NAME = 60
    const val MAX_AUDIO_CHANNELS = 32
    private const val MAX_AUDIO_LANG = 35

    /**
     * The listing is the one frame that nests objects inside an array, and the receiver
     * builds every entry from the film's own metadata — so each entry is held to the same
     * exact-field, exact-type rule as a top-level frame. `index` equal to the position is
     * what lets the phone name a track by one integer with no second key to disagree on.
     *
     * [ControlClient] hands an entry over as the platform `JSONObject` it was parsed into;
     * the JVM tests hand over plain maps. Both are read through [entryFields].
     */
    private fun audioTracks(value: Any?): Boolean {
        if (value !is List<*> || value.size !in 1..MAX_AUDIO_TRACKS) return false
        var selected = 0
        value.forEachIndexed { position, element ->
            val entry = entryFields(element) ?: return false
            if (entry.keys != audioTrackFields) return false
            if (!integer(entry["index"], position.toLong(), position.toLong())) return false
            if (!audioLang(entry["lang"])) return false
            val name = entry["name"] as? String ?: return false
            if (name.isNotEmpty() && !label(name, MAX_AUDIO_TRACK_NAME)) return false
            if (!ascii(entry["mime"], 64)) return false
            if (!integer(entry["ch"], 0, MAX_AUDIO_CHANNELS.toLong())) return false
            if (entry["ok"] !is Boolean) return false
            val sel = entry["sel"] as? Boolean ?: return false
            if (sel && ++selected > 1) return false
        }
        return true
    }

    private fun entryFields(value: Any?): Map<String, Any?>? = when (value) {
        is JSONObject -> value.keys().asSequence().associateWith { value.get(it) }
        is Map<*, *> -> if (value.keys.all { it is String }) value.mapKeys { it.key as String } else null
        else -> null
    }

    private fun audioLang(value: Any?) = value is String && value.length in 1..MAX_AUDIO_LANG &&
        value.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' }

    private fun failure(frame: Map<String, Any?>): Boolean {
        val withHttp = setOf("t", "v", "castId", "code", "retryable", "httpStatus")
        val withoutHttp = withHttp - "httpStatus"
        return (exact(frame, withHttp) || exact(frame, withoutHttp)) && id(frame["castId"]) &&
            (frame["code"] as? String) in failureCodes && frame["retryable"] is Boolean && (!frame.containsKey("httpStatus") || integer(frame["httpStatus"], 100, 599))
    }

    private fun endpoint(frame: Map<String, Any?>, fields: Set<String>): Boolean = exact(frame, fields) && version(frame) &&
        id(frame["tvId"]) && id(frame["keyId"]) && label(frame["tv"], 80) && privateIp(frame["peerIp"]) && privateIp(frame["serverHost"]) && integer(frame["serverPort"], 1, 65535) && caps(frame["cap"])
    private fun exact(frame: Map<String, Any?>, fields: Set<String>) = frame.keys == fields
    private fun version(frame: Map<String, Any?>) = integer(frame["v"], 2, 2)
    private fun id(value: Any?) = value is String && ControlProtocolV2.id(value)
    private fun key(value: Any?) = value is String && ControlProtocolV2.key(value)
    private fun caps(value: Any?) = value is List<*> && value.all { it is String } && ControlProtocolV2.canonicalCaps(value.filterIsInstance<String>())
    private fun label(value: Any?, limit: Int) = value is String && ControlProtocolV2.normalizedLabel(value, limit) == value
    private fun ascii(value: Any?, limit: Int) = value is String && value.length in 1..limit && value.all { it.code in 0x20..0x7e }
    private fun privateIp(value: Any?) = value is String && PairLaunch.isCanonicalIpv4(value)
    private fun millis(value: Any?, maximum: Long) = integer(value, 0, maximum)
    /** JSONObject retains integral JSON tokens as Int/Long; reject 2.0 and 2e0 for integer fields. */
    private fun integer(value: Any?, minimum: Long, maximum: Long): Boolean =
        (value is Int || value is Long) && (value as Number).toLong() in minimum..maximum
    private fun finiteIn(value: Any?, minimum: Double, maximum: Double): Boolean = value is Number && value.toDouble().isFinite() && value.toDouble() in minimum..maximum
}
