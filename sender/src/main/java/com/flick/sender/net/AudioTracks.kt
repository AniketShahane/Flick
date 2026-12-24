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
internal class AudioTrackPicker {
    sealed interface Request {
        data class Send(val castId: String, val track: AudioTrack) : Request
        data class Refused(val reason: String) : Request
    }

    /**
     * What one accepted listing meant. [confirmed] is a selection change that a viewer
     * made — on this phone or on the TV's remote — and that the TV has now shown in
     * effect: the only kind of change worth remembering. [first] is true once per cast.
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
    private var pendingToken = 0L
    private var notSwitched = false
    private var heardListing = false

    // The track a viewer chose for this cast, once the TV has shown it in effect. It is
    // what a TV that restarted the film from scratch is asked for again.
    private var chosenIndex: Int? = null

    // The next listing answers a reattach: it describes the TV the phone has just found
    // again, not a choice anyone made, so a difference from the listing held across the gap
    // is not a selection to remember. A TV that restarted the film comes back on its own
    // default and would otherwise overwrite the viewer's real choice with it.
    private var baselineNext = false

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
        if (castId != null) baselineNext = true
    }

    fun clear() {
        castId = null
        tracks = null
        pendingIndex = null
        pendingToken++
        notSwitched = false
        heardListing = false
        chosenIndex = null
        baselineNext = false
    }

    /** Null when the listing is not for the cast being driven, which changes nothing. */
    fun onListing(castId: String, listing: List<AudioTrack>): Listing? {
        if (castId != this.castId || listing.isEmpty()) return null
        val previous = tracks
        val first = !heardListing
        heardListing = true
        tracks = listing
        val baseline = baselineNext
        baselineNext = false
        val selected = listing.firstOrNull { it.selected }
        val pending = pendingIndex
        var confirmed: AudioTrack? = null
        var via: String? = null
        var resolved = false
        if (pending != null && selected?.index == pending) {
            pendingIndex = null
            pendingToken++
            resolved = true
            confirmed = selected
            via = "phone"
        } else if (pending != null && listing.getOrNull(pending)?.ok != true) {
            // The pick can no longer happen on this TV (its audio route changed under it),
            // so waiting out the timer would only delay saying so.
            pendingIndex = null
            pendingToken++
            notSwitched = true
        } else if (!baseline && previous != null && selected != null) {
            val before = previous.firstOrNull { it.selected }
            val lostItsTrack = before != null && listing.getOrNull(before.index)?.ok != true
            if (before?.index != selected.index && !lostItsTrack) {
                confirmed = selected
                via = "remote"
            }
        }
        val chosenNow = chosenIndex
        when {
            confirmed != null -> chosenIndex = confirmed.index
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

    /** [index] left the phone; returns the token its timeout must present. */
    fun markPending(index: Int): Long {
        pendingIndex = index
        notSwitched = false
        return ++pendingToken
    }

    /** The timeout for [token] ran out. True when that pick was still waiting. */
    fun expire(token: Long): Boolean {
        if (token != pendingToken || pendingIndex == null) return false
        pendingIndex = null
        pendingToken++
        notSwitched = true
        return true
    }

    fun dismissNotice() {
        notSwitched = false
    }

    companion object {
        /** How long a pick may stay unconfirmed before the sheet says it did not happen. */
        const val PENDING_TIMEOUT_MS = 4_000L
    }
}
