package com.flick.sender.net

import org.json.JSONArray
import org.json.JSONObject

/**
 * One entry of the TV's `audioTracks` listing (control-channel.md §7), as validated by
 * [ControlFrameSchema]. [index] is the track's ordinal among the film's audio tracks on
 * the TV and is the only thing `setAudioTrack` names.
 *
 * [name] is the container's own track title — file metadata, like the film's title — so
 * it is shown and never logged.
 */
data class AudioTrack(
    val index: Int,
    val lang: String,
    val name: String,
    val mime: String,
    val channels: Int,
    val ok: Boolean,
    val selected: Boolean,
) {
    /** What a log line may say about the track: never [name]. */
    fun logFields(): String = "index=$index lang=$lang mime=$mime ch=$channels"

    companion object {
        const val UNDETERMINED = "und"
    }
}

/** Who asked for a track: the viewer on this phone, or one of the cast's memories. */
enum class AudioTrackVia(val wire: String) { PHONE("phone"), FILM("film"), SHOW("show"), REATTACH("reattach") }

/** What the Now Playing sheet draws. [pendingIndex] is a pick the TV has not confirmed yet. */
data class AudioTracksUi(
    val castId: String,
    val tracks: List<AudioTrack>,
    val pendingIndex: Int? = null,
    val notSwitched: Boolean = false,
) {
    val selectedIndex: Int? get() = tracks.firstOrNull { it.selected }?.index
}

internal object AudioTracksWire {
    /**
     * Reads a frame [ControlFrameSchema.event] has already accepted. Null for anything
     * else, rather than a partial listing: the schema is the authority and this only
     * copies out what it checked.
     */
    fun tracks(frame: JSONObject): List<AudioTrack>? = runCatching {
        val array = frame.get("tracks") as? JSONArray ?: return null
        List(array.length()) { position ->
            val entry = array.getJSONObject(position)
            AudioTrack(
                index = entry.getInt("index"),
                lang = entry.getString("lang"),
                name = entry.getString("name"),
                mime = entry.getString("mime"),
                channels = entry.getInt("ch"),
                ok = entry.getBoolean("ok"),
                selected = entry.getBoolean("sel"),
            )
        }
    }.getOrNull()
}

/**
 * What the phone knows about the audio tracks of the cast it is driving, and the one rule
 * that keeps `setAudioTrack` safe to send at all.
 *
 * `capabilities` is frozen inside the resume HMAC, so nothing in the handshake says whether
 * a TV knows this verb — and a TV that does not closes the control socket on it. A TV that
 * has sent a listing for this exact cast is the only proof the phone gets, so [request]
 * refuses everything else. The listing is kept across a reattach of the same cast (the TV
 * that sent it is the TV still playing the film) and dropped on any other cast.
 *
 * Pure and main-confined like [PlaybackSession], which owns the one instance; the clock
 * that expires a pending pick is the session's.
 */
internal class AudioTrackPicker(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L }) {
    sealed interface Request {
        data class Send(val castId: String, val track: AudioTrack) : Request
        data class Refused(val reason: String) : Request
    }

    /**
     * What one accepted listing meant. [confirmed] is a selection change that a viewer
     * made — on this phone's sheet or on the TV's remote — and that the TV has now shown in
     * effect: the only kind of change worth remembering. A pick the memory or a reattach
     * made resolves [pendingResolved] without being [confirmed]: recording it would file
     * the memory's own guess, or an older choice re-asked, as a fresh decision of the
     * viewer's. [first] is true once per cast.
     */
    data class Listing(
        val first: Boolean,
        val confirmed: AudioTrack?,
        val confirmedVia: String?,
        val pendingResolved: Boolean,
    )

    private var castId: String? = null
    private var tracks: List<AudioTrack>? = null
    private var pendingIndex: Int? = null
    private var pendingVia: AudioTrackVia? = null
    private var pendingToken = 0L
    private var notSwitched = false

    // The pick the "didn't switch" notice is about: a listing that shows it selected after
    // all (a confirmation that outran the timeout) withdraws the notice.
    private var notSwitchedIndex: Int? = null

    // A pick that timed out, and who made it: a TV slower than the timeout still applies
    // it, and the listing that finally shows it must be read as that pick, not as a change
    // made on the TV's remote.
    private var lateIndex: Int? = null
    private var lateVia: AudioTrackVia? = null
    private var heardListing = false

    // The track a viewer chose for this cast, once the TV has shown it in effect. It is
    // what a TV that restarted the film from scratch is asked for again.
    private var chosenIndex: Int? = null

    // The next listing answers a reattach: it describes the TV the phone has just found
    // again, not a choice anyone made, so a difference from the listing held across the gap
    // is not a selection to remember. A TV that restarted the film comes back on its own
    // default and would otherwise overwrite the viewer's real choice with it.
    private var baselineNext = false

    // When the reattach that armed [baselineNext] finished: the TV does not always answer a
    // reattach with a listing, and a flag left standing would swallow the next TV-remote
    // pick as a baseline. Null while the reattach is still under way.
    private var baselineUntilMs: Long? = null

    val ui: AudioTracksUi?
        get() {
            val id = castId ?: return null
            val held = tracks ?: return null
            return AudioTracksUi(id, held, pendingIndex, notSwitched)
        }

    val chosen: Int? get() = chosenIndex

    /** A load for [castId]: a different cast forgets everything, the same one keeps it. */
    fun onLoad(castId: String) {
        if (this.castId == castId) return
        clear()
        this.castId = castId
    }

    fun onReattach() {
        if (castId == null) return
        baselineNext = true
        baselineUntilMs = null
    }

    /** The reattach is over: its listing, if any, is due within [BASELINE_GRACE_MS]. */
    fun onReattachFinished() {
        if (baselineNext) baselineUntilMs = nowMs() + BASELINE_GRACE_MS
    }

    fun clear() {
        castId = null
        tracks = null
        pendingIndex = null
        pendingVia = null
        pendingToken++
        lateIndex = null
        lateVia = null
        clearNotice()
        heardListing = false
        chosenIndex = null
        baselineNext = false
        baselineUntilMs = null
    }

    /** Null when the listing is not for the cast being driven, which changes nothing. */
    fun onListing(castId: String, listing: List<AudioTrack>): Listing? {
        if (castId != this.castId || listing.isEmpty()) return null
        val previous = tracks
        val first = !heardListing
        heardListing = true
        tracks = listing
        val deadline = baselineUntilMs
        val baseline = baselineNext && (deadline == null || nowMs() <= deadline)
        baselineNext = false
        baselineUntilMs = null
        val selected = listing.firstOrNull { it.selected }
        val before = previous?.firstOrNull { it.selected }
        // Withdrawn by the track it is about turning up selected, or by any change of
        // selection: either way the notice no longer describes what the TV is playing.
        if (notSwitched && selected != null &&
            (selected.index == notSwitchedIndex || (previous != null && selected.index != before?.index))
        ) {
            clearNotice()
        }
        val pending = pendingIndex
        val late = lateIndex
        val lateBy = lateVia
        if (late != null && selected != null && (selected.index == late || selected.index != before?.index)) {
            lateIndex = null
            lateVia = null
        }
        var confirmed: AudioTrack? = null
        var via: String? = null
        var resolved = false
        var settled: AudioTrack? = null
        if (pending != null && selected?.index == pending) {
            val pickedBy = pendingVia
            pendingIndex = null
            pendingVia = null
            pendingToken++
            resolved = true
            settled = selected
            if (pickedBy == AudioTrackVia.PHONE) {
                confirmed = selected
                via = AudioTrackVia.PHONE.wire
            }
        } else if (pending != null && listing.getOrNull(pending)?.ok != true) {
            // The pick can no longer happen on this TV (its audio route changed under it),
            // so waiting out the timer would only delay saying so.
            pendingIndex = null
            pendingVia = null
            pendingToken++
            notSwitched = true
            notSwitchedIndex = pending
        } else if (pending == null && late != null && selected?.index == late && selected.index != before?.index) {
            settled = selected
            if (lateBy == AudioTrackVia.PHONE) {
                confirmed = selected
                via = AudioTrackVia.PHONE.wire
            }
        } else if (!baseline && previous != null && selected != null) {
            val lostItsTrack = before != null && listing.getOrNull(before.index)?.ok != true
            if (before?.index != selected.index && !lostItsTrack) {
                confirmed = selected
                via = "remote"
            }
        }
        val chosenNow = chosenIndex
        when {
            confirmed != null -> chosenIndex = confirmed.index
            // The memory's pick, or a re-asked choice, is the track this cast plays now and
            // what a restarted TV must be asked for — it is only not the viewer's decision.
            settled != null -> chosenIndex = settled.index
            // The TV forgets a choice its route can no longer play, and so does the phone:
            // asking a restarted TV for it again would only be refused.
            chosenNow != null && listing.getOrNull(chosenNow)?.ok != true -> chosenIndex = null
        }
        return Listing(first, confirmed, via, resolved)
    }

    /**
     * Whether [index] may go on the wire now. [force] re-asks for a track the held listing
     * already shows selected — the restart case, where that listing predates the TV's
     * fresh start.
     */
    fun request(index: Int, force: Boolean = false): Request {
        val id = castId ?: return Request.Refused("no_cast")
        val held = tracks ?: return Request.Refused("no_listing")
        val track = held.getOrNull(index) ?: return Request.Refused("unknown_index")
        if (!track.ok) return Request.Refused("not_ok")
        if (!force && track.selected && pendingIndex == null) return Request.Refused("already_selected")
        if (!force && pendingIndex == index) return Request.Refused("already_pending")
        return Request.Send(id, track)
    }

    /** [index] left the phone at [via]'s asking; returns the token its timeout must present. */
    fun markPending(index: Int, via: AudioTrackVia): Long {
        pendingIndex = index
        pendingVia = via
        lateIndex = null
        lateVia = null
        clearNotice()
        return ++pendingToken
    }

    /** The timeout for [token] ran out. True when that pick was still waiting. */
    fun expire(token: Long): Boolean {
        val index = pendingIndex
        if (token != pendingToken || index == null) return false
        lateIndex = index
        lateVia = pendingVia
        pendingIndex = null
        pendingVia = null
        pendingToken++
        notSwitched = true
        notSwitchedIndex = index
        return true
    }

    fun dismissNotice() = clearNotice()

    private fun clearNotice() {
        notSwitched = false
        notSwitchedIndex = null
    }

    companion object {
        /** How long a pick may stay unconfirmed before the sheet says it did not happen. */
        const val PENDING_TIMEOUT_MS = 4_000L

        /** How long after a reattach finishes its answering listing is still awaited. */
        const val BASELINE_GRACE_MS = 3_000L
    }
}
