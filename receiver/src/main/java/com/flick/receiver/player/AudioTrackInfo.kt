package com.flick.receiver.player

import com.flick.receiver.util.IncidentJournal
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import com.flick.receiver.net.normalizeLabel

/**
 * One audio track of the playing film, as Media3 reports it right now.
 *
 * [index] is the track's ordinal among EVERY audio track of the film in Media3
 * `Tracks` order — supported or not — and is the only handle that crosses the
 * control wire or survives a reload. The `(group, track)` pair is positional
 * and only good against the listing it came from; Media3 keys overrides by
 * `TrackGroup` equality, and a reload that merges a sideloaded subtitle renames
 * every group, so nothing may hold on to one.
 *
 * Raw values, exactly as the container declared them. The wire canonicalises
 * them (`audioTrackWireEntry`) and the panel names them; neither job belongs to
 * the reading.
 */
data class AudioTrackInfo(
    val index: Int,
    val groupIndex: Int,
    val trackIndex: Int,
    /** `Format.language`; null when the container named none. */
    val language: String?,
    /** `Format.label` — the container's own track title. File metadata, never logged. */
    val label: String?,
    /** `Format.sampleMimeType`, e.g. `audio/eac3-joc`. */
    val mimeType: String?,
    /** `Format.channelCount`, or [Format.NO_VALUE]. */
    val channelCount: Int,
    /** This TV can play it right now — `Tracks.Group.isTrackSupported`. */
    val supported: Boolean,
    val selected: Boolean,
)

/**
 * Every audio track in [tracks], in Media3 order, numbered by ordinal.
 *
 * Unsupported tracks are listed, unlike the subtitles panel's: a film whose
 * only commentary is DTS has to be able to say so rather than look like a film
 * with one track, and the phone is told the same thing.
 *
 * Pure: no player state, no side effects.
 */
fun audioTracksFrom(tracks: Tracks): List<AudioTrackInfo> {
    val result = mutableListOf<AudioTrackInfo>()
    tracks.groups.forEachIndexed { groupIndex, group ->
        if (group.type != C.TRACK_TYPE_AUDIO) return@forEachIndexed
        for (trackIndex in 0 until group.length) {
            val format = group.getTrackFormat(trackIndex)
            result += AudioTrackInfo(
                index = result.size,
                groupIndex = groupIndex,
                trackIndex = trackIndex,
                language = format.language,
                label = format.label,
                mimeType = format.sampleMimeType,
                channelCount = format.channelCount,
                supported = group.isTrackSupported(trackIndex),
                selected = group.isTrackSelected(trackIndex),
            )
        }
    }
    // Audio has one renderer, so Media3 never reports two; the wire's "at most one
    // selected" rule is enforced here anyway so no reader downstream has to.
    val first = result.indexOfFirst { it.selected }
    return if (first < 0) result else result.mapIndexed { i, t -> if (t.selected && i != first) t.copy(selected = false) else t }
}

/**
 * The override that selects the track at ordinal [index] in the LIVE [tracks],
 * or null when the ordinal no longer resolves there. Resolving against the live
 * listing every time is the point: the group it names is the group Media3 holds
 * now, not the one it held when the choice was made.
 */
internal fun audioTrackOverride(tracks: Tracks, index: Int): TrackSelectionOverride? {
    if (index < 0) return null
    var ordinal = 0
    for (group in tracks.groups) {
        if (group.type != C.TRACK_TYPE_AUDIO) continue
        if (index < ordinal + group.length) return TrackSelectionOverride(group.mediaTrackGroup, index - ordinal)
        ordinal += group.length
    }
    return null
}

/**
 * [current] with the audio track at [override] forced on, and [language]
 * preferred, so a player rebuilt from these parameters — or a reload whose
 * groups no longer equal the override's — still opens on the right language
 * before the override is re-applied.
 *
 * A track with no usable language (`und`, blank) clears the preference rather than
 * leaving the previous pick's: a stale `hi` would open a rebuilt player on Hindi and
 * the re-application would then switch it back — an audible blip.
 */
internal fun audioTrackParameters(
    current: TrackSelectionParameters,
    override: TrackSelectionOverride,
    language: String?,
): TrackSelectionParameters = current.buildUpon()
    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
    .setOverrideForType(override)
    .apply {
        val preferred = preferredAudioLanguage(language)
        if (preferred != null) setPreferredAudioLanguages(preferred) else setPreferredAudioLanguages()
    }
    .build()

/** [current] with no trace of a viewer's audio choice: Media3 picks the film's own default. */
internal fun clearedAudioTrackParameters(current: TrackSelectionParameters): TrackSelectionParameters =
    current.buildUpon()
        .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
        .setPreferredAudioLanguages()
        .build()

/** A language Media3 can prefer, or null for none / `und`. */
internal fun preferredAudioLanguage(language: String?): String? =
    language?.trim()?.takeIf { it.isNotEmpty() && !it.equals(C.LANGUAGE_UNDETERMINED, ignoreCase = true) }

/** The viewer's pick for the running cast: an ordinal plus the language it had when picked. */
data class AudioTrackChoice(val index: Int, val language: String?)

/** What a pick resolves to against the live listing — see [audioTrackPick]. */
enum class AudioTrackPick(val wire: String) {
    APPLY("apply"),
    ALREADY_SELECTED("already_selected"),
    UNKNOWN_INDEX("unknown_index"),
    UNSUPPORTED("unsupported"),
    NO_PLAYER("no_player"),
}

/**
 * Whether a pick of [index] changes anything. Only [AudioTrackPick.APPLY] may
 * touch the player; every other answer leaves the film exactly as it is.
 */
fun audioTrackPick(index: Int, listing: List<AudioTrackInfo>): AudioTrackPick {
    val track = listing.getOrNull(index) ?: return AudioTrackPick.UNKNOWN_INDEX
    return when {
        !track.supported -> AudioTrackPick.UNSUPPORTED
        track.selected -> AudioTrackPick.ALREADY_SELECTED
        else -> AudioTrackPick.APPLY
    }
}

/** What a fresh listing asks of a standing choice — see [audioChoiceAction]. */
enum class AudioChoiceAction { KEEP, REAPPLY, FORGET }

/**
 * The re-application rule, run on every `onTracksChanged`.
 *
 * An empty listing is a reload's transient `Tracks.EMPTY`, not a film without
 * audio, so it decides nothing. A choice the listing cannot resolve is kept
 * rather than forgotten for the same reason. A chosen track that turned
 * unsupported — the audio route changed under it — is forgotten, so Media3 is
 * free to pick one that plays. Re-applying only while the selection differs is
 * what keeps the re-application from looping on its own confirmation.
 */
fun audioChoiceAction(choice: AudioTrackChoice?, listing: List<AudioTrackInfo>): AudioChoiceAction {
    if (choice == null || listing.isEmpty()) return AudioChoiceAction.KEEP
    val track = listing.getOrNull(choice.index) ?: return AudioChoiceAction.KEEP
    return when {
        !track.supported -> AudioChoiceAction.FORGET
        track.selected -> AudioChoiceAction.KEEP
        else -> AudioChoiceAction.REAPPLY
    }
}

/**
 * [audioChoiceAction] carried out on [player], whose `onTracksChanged` delivered
 * [tracks]. Returns what was done: [AudioChoiceAction.REAPPLY] only when an override
 * was actually set. Main thread only, like every `Player` call.
 */
internal fun reconcileAudioChoice(player: Player, choice: AudioTrackChoice?, tracks: Tracks, listing: List<AudioTrackInfo>): AudioChoiceAction =
    when (audioChoiceAction(choice, listing)) {
        AudioChoiceAction.REAPPLY -> {
            val override = audioTrackOverride(tracks, checkNotNull(choice).index)
            if (override == null) {
                AudioChoiceAction.KEEP
            } else {
                player.trackSelectionParameters = audioTrackParameters(player.trackSelectionParameters, override, choice.language)
                AudioChoiceAction.REAPPLY
            }
        }
        AudioChoiceAction.FORGET -> {
            player.trackSelectionParameters = clearedAudioTrackParameters(player.trackSelectionParameters)
            AudioChoiceAction.FORGET
        }
        AudioChoiceAction.KEEP -> AudioChoiceAction.KEEP
    }

/**
 * A pick of ordinal [index] carried out on [player] against its live tracks. The
 * returned track is the one picked, when the ordinal resolved; only
 * [AudioTrackPick.APPLY] touched the player. Main thread only.
 */
internal fun pickAudioTrack(player: Player, index: Int): Pair<AudioTrackPick, AudioTrackInfo?> {
    val tracks = player.currentTracks
    val listing = audioTracksFrom(tracks)
    val pick = audioTrackPick(index, listing)
    val track = listing.getOrNull(index)
    if (pick != AudioTrackPick.APPLY) return pick to track
    val override = audioTrackOverride(tracks, index) ?: return AudioTrackPick.UNKNOWN_INDEX to null
    player.trackSelectionParameters = audioTrackParameters(player.trackSelectionParameters, override, track?.language)
    return pick to track
}

/**
 * The track's language as its own speakers write it ("हिन्दी", "Español"), or
 * null when the container declared none the platform can name. Same rules as
 * the subtitles panel, minus its preference for a container title — on an audio
 * row the language is the headline and the title is the qualifier.
 */
fun audioTrackLanguageName(language: String?): String? = subtitleTrackLabel(containerLabel = null, language = language)

/** The container title as the panel may print it: one line, trimmed, or null. */
fun audioTrackTitle(label: String?): String? =
    label?.let { normalizeLabel(it, MAX_PANEL_TITLE_CODE_POINTS) }?.trim()?.takeIf { it.isNotEmpty() }

private const val MAX_PANEL_TITLE_CODE_POINTS = 80

/** log-upload §3 `audio_track`: a pick's result with the track's codec token and channels. */
internal object AudioTrackJournal {
    private val UNSAFE = Regex("[^a-z0-9_]")

    /** `channels` only when the track names a count. */
    fun fields(result: String, via: String, track: AudioTrackInfo?): List<Pair<String, Any?>> {
        val out = mutableListOf<Pair<String, Any?>>("result" to result, "via" to via, "codec" to codec(track?.mimeType))
        track?.channelCount?.takeIf { it > 0 }?.let { out += "channels" to it }
        return out
    }

    /** `audio/eac3-joc` → `eac3_joc`; `unknown` without a MIME type. */
    fun codec(mimeType: String?): String {
        val raw = mimeType?.lowercase()?.substringAfter('/')?.takeIf { it.isNotEmpty() } ?: return "unknown"
        val token = raw.replace(UNSAFE, "_").take(24)
        return if (token.first().isLetter()) token else "a$token".take(24)
    }

    fun record(result: String, via: String, track: AudioTrackInfo?) {
        IncidentJournal.record("audio_track", *fields(result, via, track).toTypedArray())
    }
}
