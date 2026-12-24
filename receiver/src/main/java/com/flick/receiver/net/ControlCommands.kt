package com.flick.receiver.net

/**
 * A sideloaded subtitle the sender is serving alongside the media, already
 * validated against the same pinning rules as the media URL. Absent means the
 * cast carries no external subtitle at all — the container's own text tracks
 * are the only ones offered.
 */
data class ExternalSubtitle(
    val url: String,
    val label: String,
    /** BCP-47; null when the sender could not determine one. */
    val language: String?,
)

interface ControlCommands {
    /**
     * Returns the retained outcome synchronously, before the server acknowledges a cast.
     * [keyId] is the phone the frame came from.
     */
    fun onLoadMedia(
        controlLeaseGeneration: Long,
        castId: String,
        url: String,
        title: String,
        durationMs: Long,
        startMs: Long,
        subtitle: ExternalSubtitle?,
        keyId: String? = null,
    ): ControlCastResult
    /**
     * A repeated `loadMedia` for the cast that is already running. Returns a new
     * outcome only when the frame asks for something the running session cannot
     * express without re-preparing — today, a different external subtitle.
     * Returning null means nothing actionable changed and the retained result is
     * still the honest answer, so an ordinary retransmit never costs a re-buffer.
     */
    fun onReloadMedia(
        controlLeaseGeneration: Long,
        castId: String,
        url: String,
        title: String,
        durationMs: Long,
        startMs: Long,
        subtitle: ExternalSubtitle?,
        keyId: String? = null,
    ): ControlCastResult?
    fun replayResult(castId: String): ControlCastResult?

    /**
     * A `loadMedia` that may be [keyId]'s phone reattaching to the film it is already
     * driving — after its socket died, or after its new socket took the lease over.
     * Returns the `loadReady` to answer with only when the running cast is kept
     * exactly as it is; null means the frame is handled as it always was. Never
     * touches the player.
     */
    fun onReadoptMedia(
        controlLeaseGeneration: Long,
        keyId: String,
        castId: String,
        url: String,
    ): ControlCastResult.Ready?

    /** The cast owned by lease [fromGeneration] now belongs to lease [toGeneration]. */
    fun onControlLeaseMoved(fromGeneration: Long, toGeneration: Long)

    /**
     * [keyId]'s phone holds control lease [leaseGeneration], installed on a TV that was
     * holding no cast for any socket. It says nothing about a film: a phone that means
     * to keep one says so with the `loadMedia` that follows. The lease installed before
     * it is gone by then, and no [onControlLost] is owed for one that was displaced.
     */
    fun onPhoneReturned(keyId: String, leaseGeneration: Long)

    /** [keyId] was forgotten on this TV; null is every phone. */
    fun onPhoneForgotten(keyId: String?)

    /**
     * Called only for the currently-owned control generation. [keyId] is the phone
     * that held it, when the loss can name one.
     */
    fun onControlLost(generation: Long, reason: ControlLossReason, keyId: String?)
    fun onPlay(castId: String)
    fun onPause(castId: String)
    fun onSeek(castId: String, posMs: Long)
    fun onSkip(castId: String, deltaMs: Long)
    fun onSetVolume(castId: String, level: Float)

    /**
     * An explicit picture rotation, in quarter turns applied ON TOP of whatever
     * the container declares. The phone is asserting an orientation here; it
     * gives up the receiver's own reading of the file by doing so.
     */
    fun onSetRotation(castId: String, degrees: Int)

    /**
     * The other half of the same verb: give the reading back. Separate from
     * [onSetRotation] because Auto is not a turn — it is the verdict the
     * receiver recomputes for whatever is playing, and no degree stands for it.
     */
    fun onSetAutoRotation(castId: String)

    /**
     * A/V sync nudge for the running cast. Positive means audio heard LATER than
     * the picture; the range and step are `AudioDelayPolicy`'s, and the server has
     * already refused anything outside them. Never reported back — the phone is
     * the display source of truth.
     */
    fun onSetAudioDelay(castId: String, delayMs: Int)

    /**
     * The phone picked the audio track at ordinal [index] (0..15, already bounded by
     * the server) from a listing this TV sent it. Resolved against the LIVE tracks;
     * every outcome is answered with a listing, so the phone's pending pick resolves.
     */
    fun onSetAudioTrack(castId: String, index: Int)
    /** True only when this cancelled the current pre-ready cast. */
    fun onCancelLoad(castId: String): Boolean
    /** True only when this stopped the current preparing or active cast. */
    fun onStop(castId: String): Boolean
}

/**
 * Why the control lease went away — the close reason the server already computes and
 * used to discard on the way to [ControlCommands.onControlLost].
 *
 * [announces] is the whole of what the distinction buys: a Forget or a superseding
 * connection is this TV's own doing, and a card blaming the network for it would be
 * false. Only a socket that simply stopped answering is worth a sentence on screen.
 */
enum class ControlLossReason(val wire: String, val announces: Boolean) {
    /**
     * The socket ended while it still held the lease: nothing on this TV took it away.
     * Also a lease revoked by [ControlServer.relisten], whose socket went with the
     * address the platform removed under it.
     */
    DROPPED("dropped", announces = true),

    /** This TV stopped its own server — a rebind or a teardown, each explained by itself. */
    CLOSED("closed", announces = false),
    FORGOTTEN("forgotten", announces = false),
    REVOKED("revoked", announces = false),
    SUPERSEDED("superseded", announces = false),
}

sealed interface ControlCastResult {
    data class Accepted(val castId: String) : ControlCastResult
    data class Ready(val castId: String, val probeLatencyMs: Long, val startupMs: Long) : ControlCastResult
    data class Failed(
        val castId: String,
        val code: CastFailureCode,
        val retryable: Boolean,
        val httpStatus: Int? = null,
        val beforeReady: Boolean = true,
    ) : ControlCastResult
    data class Stopped(val castId: String) : ControlCastResult
}

enum class CastFailureCode(val wire: String) {
    NO_COMPATIBLE_LAN("no_compatible_lan"), MEDIA_BIND_FAILED("media_bind_failed"), HOST_MISMATCH("host_mismatch"),
    MEDIA_UNREACHABLE("media_unreachable"), SENDER_NOT_SERVING("sender_not_serving"), HTTP_REJECTED("http_rejected"),
    TV_BACKGROUNDED("tv_backgrounded"), MALFORMED_MEDIA("malformed_media"), UNSUPPORTED_CONTAINER("unsupported_container"),
    UNSUPPORTED_VIDEO_FORMAT("unsupported_video_format"), UNSUPPORTED_VIDEO_CODEC("unsupported_video_codec"),
    UNSUPPORTED_HDR_PROFILE("unsupported_hdr_profile"), DECODER_INIT("decoder_init"), STARTUP_TIMEOUT("startup_timeout"),
    CONTROL_DISCONNECTED("control_disconnected"), ACTIVE_CAST_BUSY("active_cast_busy"), PROTOCOL_ERROR("protocol_error"), UNKNOWN("unknown")
}
