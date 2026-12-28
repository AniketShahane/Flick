package com.flick.receiver.player

/** A cast's playback counters as the player kept them; see [SessionPlayer.castStats]. */
data class CastStats(
    val rebuffers: Int,
    val rebufferMs: Long,
    val droppedFrames: Long,
    val playedMs: Long,
    val videoMimeType: String?,
    val videoCodecs: String?,
    val colorTransfer: Int,
    val height: Int,
    val decoderName: String?,
    /** Bits/s; 0 when the container declared none. */
    val peakBitrate: Int,
    /** Bits/s; 0 when the container declared none. */
    val averageBitrate: Int = 0,
) {
    /**
     * This run's counters added to [later]'s, for a cast whose player was started again: the
     * counts and times add up, and the film's own properties are the later run's where it knows them.
     */
    operator fun plus(later: CastStats): CastStats = CastStats(
        rebuffers = rebuffers + later.rebuffers,
        rebufferMs = rebufferMs + later.rebufferMs,
        droppedFrames = droppedFrames + later.droppedFrames,
        playedMs = playedMs + later.playedMs,
        videoMimeType = later.videoMimeType ?: videoMimeType,
        videoCodecs = if (later.videoMimeType != null) later.videoCodecs else videoCodecs,
        colorTransfer = if (later.colorTransfer != -1) later.colorTransfer else colorTransfer,
        height = if (later.height > 0) later.height else height,
        decoderName = later.decoderName ?: decoderName,
        peakBitrate = maxOf(peakBitrate, later.peakBitrate),
        averageBitrate = if (later.averageBitrate > 0) later.averageBitrate else averageBitrate,
    )

    companion object {
        val NONE = CastStats(0, 0L, 0L, 0L, null, null, -1, 0, null, 0, 0)
    }
}

/** Time spent playing: windows opened and closed by `onIsPlayingChanged`, on the elapsed-realtime clock. */
class PlayTimeWindow {
    private var closedMs = 0L
    private var openSinceMs = NOT_PLAYING

    fun onPlaying(playing: Boolean, nowMs: Long) {
        if (playing) {
            if (openSinceMs == NOT_PLAYING) openSinceMs = nowMs
        } else if (openSinceMs != NOT_PLAYING) {
            closedMs += (nowMs - openSinceMs).coerceAtLeast(0L)
            openSinceMs = NOT_PLAYING
        }
    }

    /** Closed windows plus the one still open at [nowMs]. */
    fun totalMs(nowMs: Long): Long =
        closedMs + if (openSinceMs == NOT_PLAYING) 0L else (nowMs - openSinceMs).coerceAtLeast(0L)

    fun reset() {
        closedMs = 0L
        openSinceMs = NOT_PLAYING
    }

    private companion object {
        const val NOT_PLAYING = Long.MIN_VALUE
    }
}

/** The journal tokens of [CastStats] (log-upload §3 `cast_summary`, TV fields). */
object CastStatsTokens {
    private val UNSAFE = Regex("[^A-Za-z0-9_]")
    private const val MAX_TOKEN = 40

    /** `hevc`, `dvhe`, `dvh1`, `avc`, `av1`, `vp9`, …; `none` with no video, `other` for the rest. */
    fun video(mimeType: String?, codecs: String?): String {
        val mime = mimeType?.lowercase() ?: return "none"
        if (mime == "video/dolby-vision") {
            val profile = codecs?.substringBefore('.')?.lowercase()
            return if (profile != null && profile.matches(Regex("d[a-z0-9]{3}"))) profile else "dv"
        }
        return when (mime) {
            "video/hevc" -> "hevc"
            "video/avc" -> "avc"
            "video/av01" -> "av1"
            "video/x-vnd.on2.vp9" -> "vp9"
            "video/x-vnd.on2.vp8" -> "vp8"
            "video/mpeg2" -> "mpeg2"
            "video/mp4v-es" -> "mpeg4"
            "video/3gpp" -> "h263"
            else -> "other"
        }
    }

    /** `none`, `hdr10`, `hlg` or `dv`. HDR10+ reports as `hdr10`: see [hdrPresentationOf]. */
    fun hdr(mimeType: String?, colorTransfer: Int): String = when (hdrPresentationOf(mimeType, colorTransfer)) {
        HdrPresentation.DolbyVision -> "dv"
        HdrPresentation.Hdr10 -> "hdr10"
        HdrPresentation.Hlg -> "hlg"
        else -> "none"
    }

    /** The decoder's name with every character the journal grammar refuses as `_`. */
    fun decoder(name: String?): String {
        val raw = name?.takeIf { it.isNotBlank() } ?: return "none"
        val safe = raw.replace(UNSAFE, "_").take(MAX_TOKEN)
        return if (safe.first().isLetter()) safe else "d$safe".take(MAX_TOKEN)
    }

    /** The cast-end fields; `height`, `peak_kbps` and `avg_kbps` only when known. */
    fun fields(stats: CastStats): List<Pair<String, Any?>> {
        val out = ArrayList<Pair<String, Any?>>(10)
        out += "watched_s" to stats.playedMs / 1000
        out += "rebuffers" to stats.rebuffers
        out += "rebuffer_ms" to stats.rebufferMs
        out += "dropped_frames" to stats.droppedFrames
        out += "video" to video(stats.videoMimeType, stats.videoCodecs)
        out += "hdr" to hdr(stats.videoMimeType, stats.colorTransfer)
        if (stats.height > 0) out += "height" to stats.height
        out += "decoder" to decoder(stats.decoderName)
        if (stats.peakBitrate > 0) out += "peak_kbps" to stats.peakBitrate / 1000
        if (stats.averageBitrate > 0) out += "avg_kbps" to stats.averageBitrate / 1000
        return out
    }
}
