package com.flick.sender.media

import android.content.Context
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.flick.sender.net.AudioTrack
import com.flick.sender.net.AudioTrackVia
import com.flick.sender.net.ControlFrameSchema
import com.flick.sender.net.ControlProtocolV2
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.json.JSONObject

private const val AUDIO_TRACK_DATASTORE_NAME = "flick_audio_track"

/**
 * Its own file for [AudioDelayMemoryStore]'s reasons: Preferences DataStore rewrites the
 * whole file on every edit, and a corrupt file costs only the feature that owns it.
 */
private val Context.audioTrackDataStore by preferencesDataStore(
    name = AUDIO_TRACK_DATASTORE_NAME,
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
    scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
)

/**
 * The track a viewer chose for one film. The index alone is not trusted on the way back:
 * it is an ordinal on the TV, and a different TV (or one whose audio route can no longer
 * play a track) lists the same file differently, so the track's own facts travel with it.
 */
internal data class AudioTrackFilmRecord(
    val index: Int,
    val lang: String,
    val name: String,
    val mime: String,
    val channels: Int,
    val updatedAtEpochMs: Long,
)

/** The language a viewer chose for one show: what the next episode should start in. */
internal data class AudioTrackShowRecord(val lang: String, val updatedAtEpochMs: Long)

internal sealed interface AudioTrackMemoryState {
    data object Loading : AudioTrackMemoryState
    data class Ready(
        val films: Map<String, AudioTrackFilmRecord>,
        val shows: Map<String, AudioTrackShowRecord>,
    ) : AudioTrackMemoryState
}

/** A pick the memory makes for a cast's first listing. */
internal data class AudioTrackRecall(val index: Int, val via: AudioTrackVia)

internal object AudioTrackMemoryPolicy {
    /** The audio-delay store's bound, for its reason: every edit rewrites the whole file. */
    const val MAX_FILMS = 100
    const val MAX_SHOWS = 100

    /**
     * The show an episode belongs to, keyed the way the TV library's catalog keys a show it
     * found no TMDB match for. Read from the file name alone, never from poster art: art
     * arrives (or is cleared) independently of the cast, and a key that flipped between
     * `tv:` and `name:` with it would forget the show's language every time it did.
     */
    fun showKey(fileName: String): String? {
        val parsed = VideoNames.parse(fileName)
        val title = parsed.title?.takeIf { it.isNotBlank() } ?: return null
        if (parsed.season == null || parsed.episode == null) return null
        val folded = FoldedText.fold(title).takeIf { it.isNotBlank() } ?: return null
        return "name:$folded"
    }

    /**
     * The track a cast's first listing should be moved to, or null to leave the TV's own
     * choice alone. Only a track this TV can play is ever named, and never the one already
     * playing.
     *
     * The film's record wins: it is the exact track. Its index is believed only while the
     * track there still is the remembered one; otherwise the single track that matches all
     * its facts is, and two equal candidates are no answer. With nothing for the film, an
     * episode takes the show's language — unless the TV already started in it, which is a
     * choice the viewer would not see changed.
     */
    fun recall(
        tracks: List<AudioTrack>,
        film: AudioTrackFilmRecord?,
        show: AudioTrackShowRecord?,
    ): AudioTrackRecall? {
        val selected = tracks.firstOrNull { it.selected }
        if (film != null) {
            val atIndex = tracks.getOrNull(film.index)?.takeIf {
                it.lang.equals(film.lang, ignoreCase = true) && it.mime == film.mime && it.channels == film.channels
            }
            val match = atIndex ?: tracks.filter {
                it.lang.equals(film.lang, ignoreCase = true) && it.name == film.name &&
                    it.mime == film.mime && it.channels == film.channels
            }.singleOrNull()
            if (match != null && match.ok) {
                return if (match.selected) null else AudioTrackRecall(match.index, AudioTrackVia.FILM)
            }
        }
        if (show == null) return null
        if (selected != null && selected.lang.equals(show.lang, ignoreCase = true)) return null
        val match = tracks.firstOrNull { it.ok && it.lang.equals(show.lang, ignoreCase = true) } ?: return null
        return AudioTrackRecall(match.index, AudioTrackVia.SHOW)
    }

    /** A show memory of "undetermined" would only ever pick a track nobody can name. */
    fun showWorthy(lang: String): Boolean = !lang.equals(AudioTrack.UNDETERMINED, ignoreCase = true)

    fun evicted(records: List<Pair<String, Long>>, maximum: Int): String? {
        if (records.size < maximum) return null
        return records.minByOrNull { it.second }?.first
    }
}

/**
 * JSON rather than a delimited string, because [AudioTrackFilmRecord.name] is free text.
 * A value is read back under the wire's own rules: anything this app could not have
 * written reads as no memory, never as a repaired one.
 */
internal object AudioTrackMemoryCodec {
    fun encodeFilm(record: AudioTrackFilmRecord): String = JSONObject()
        .put("i", record.index)
        .put("l", record.lang)
        .put("n", record.name)
        .put("m", record.mime)
        .put("c", record.channels)
        .put("u", record.updatedAtEpochMs)
        .toString()

    fun encodeShow(record: AudioTrackShowRecord): String = JSONObject()
        .put("l", record.lang)
        .put("u", record.updatedAtEpochMs)
        .toString()

    fun decodeFilm(value: String): AudioTrackFilmRecord? = runCatching {
        val json = JSONObject(value)
        if (json.keys().asSequence().toSet() != setOf("i", "l", "n", "m", "c", "u")) return null
        val index = (json.get("i") as? Int)?.takeIf { it in 0 until ControlFrameSchema.MAX_AUDIO_TRACKS } ?: return null
        val lang = (json.get("l") as? String)?.takeIf(::lang) ?: return null
        val name = (json.get("n") as? String)?.takeIf(::name) ?: return null
        val mime = (json.get("m") as? String)?.takeIf(::mime) ?: return null
        val channels = (json.get("c") as? Int)?.takeIf { it in 0..ControlFrameSchema.MAX_AUDIO_CHANNELS } ?: return null
        val updated = updatedAt(json.get("u")) ?: return null
        AudioTrackFilmRecord(index, lang, name, mime, channels, updated)
    }.getOrNull()

    fun decodeShow(value: String): AudioTrackShowRecord? = runCatching {
        val json = JSONObject(value)
        if (json.keys().asSequence().toSet() != setOf("l", "u")) return null
        val lang = (json.get("l") as? String)?.takeIf(::lang)?.takeIf(AudioTrackMemoryPolicy::showWorthy) ?: return null
        val updated = updatedAt(json.get("u")) ?: return null
        AudioTrackShowRecord(lang, updated)
    }.getOrNull()

    private fun lang(value: String) = value.length in 1..35 &&
        value.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' }

    private fun name(value: String) = value.isEmpty() ||
        ControlProtocolV2.normalizedLabel(value, ControlFrameSchema.MAX_AUDIO_TRACK_NAME) == value

    private fun mime(value: String) = value.length in 1..64 && value.all { it.code in 0x20..0x7e }

    private fun updatedAt(value: Any?): Long? = when (value) {
        is Int -> value.toLong()
        is Long -> value
        else -> null
    }?.takeIf { it >= 0L }
}

/** One confirmed choice to write: always the film, and the show when the cast is an episode. */
internal data class AudioTrackMemoryWrite(
    val fingerprint: String,
    val showKey: String?,
    val track: AudioTrack,
    override val complete: (Boolean) -> Unit,
) : StoreWrite

internal class AudioTrackMemoryStore(
    context: Context,
    scope: CoroutineScope,
    private val wallClockMs: () -> Long = System::currentTimeMillis,
) {
    private val dataStore = context.applicationContext.audioTrackDataStore

    private val writes = Channel<AudioTrackMemoryWrite>(Channel.UNLIMITED)

    val state: StateFlow<AudioTrackMemoryState> = dataStore.data
        .map<Preferences, AudioTrackMemoryState> { preferences ->
            val films = HashMap<String, AudioTrackFilmRecord>()
            val shows = HashMap<String, AudioTrackShowRecord>()
            preferences.asMap().forEach { (key, value) ->
                if (value !is String) return@forEach
                when {
                    key.name.startsWith(FILM_PREFIX) ->
                        AudioTrackMemoryCodec.decodeFilm(value)?.let { films[key.name.removePrefix(FILM_PREFIX)] = it }
                    key.name.startsWith(SHOW_PREFIX) ->
                        AudioTrackMemoryCodec.decodeShow(value)?.let { shows[key.name.removePrefix(SHOW_PREFIX)] = it }
                }
            }
            AudioTrackMemoryState.Ready(films, shows)
        }
        // The delay store's rule: `catch` would end the flow for the life of the process,
        // and a cast reads this without waiting, so publish fail-open and keep retrying.
        .retryWhen { failure, attempt ->
            if (failure !is IOException) return@retryWhen false
            if (attempt == 0L) emit(AudioTrackMemoryState.Ready(emptyMap(), emptyMap()))
            delay(readRetryDelayMs(attempt))
            true
        }
        .stateIn(scope, SharingStarted.Eagerly, AudioTrackMemoryState.Loading)

    init {
        scope.launch { drainStoreWrites(writes) { persist(it) } }
    }

    fun remember(fingerprint: String, showKey: String?, track: AudioTrack, complete: (Boolean) -> Unit = {}) {
        if (writes.trySend(AudioTrackMemoryWrite(fingerprint, showKey, track, complete)).isFailure) complete(false)
    }

    private suspend fun persist(write: AudioTrackMemoryWrite): Boolean {
        repeat(MAX_WRITE_ATTEMPTS) { attempt ->
            try {
                dataStore.edit { preferences ->
                    val now = wallClockMs()
                    val track = write.track
                    val filmKey = stringPreferencesKey(FILM_PREFIX + write.fingerprint)
                    if (!preferences.contains(filmKey)) prune(preferences, FILM_PREFIX, AudioTrackMemoryPolicy.MAX_FILMS)
                    preferences[filmKey] = AudioTrackMemoryCodec.encodeFilm(
                        AudioTrackFilmRecord(track.index, track.lang, track.name, track.mime, track.channels, now),
                    )
                    val show = write.showKey
                    if (show != null && AudioTrackMemoryPolicy.showWorthy(track.lang)) {
                        val showKey = stringPreferencesKey(SHOW_PREFIX + show)
                        if (!preferences.contains(showKey)) prune(preferences, SHOW_PREFIX, AudioTrackMemoryPolicy.MAX_SHOWS)
                        preferences[showKey] = AudioTrackMemoryCodec.encodeShow(AudioTrackShowRecord(track.lang, now))
                    }
                }
                return true
            } catch (_: IOException) {
                if (attempt + 1 == MAX_WRITE_ATTEMPTS) return false
                delay(WRITE_RETRY_DELAY_MS)
            }
        }
        return false
    }

    private fun prune(preferences: MutablePreferences, prefix: String, maximum: Int) {
        val records = preferences.asMap().mapNotNull { (key, value) ->
            if (!key.name.startsWith(prefix) || value !is String) return@mapNotNull null
            val updated = if (prefix == FILM_PREFIX) {
                AudioTrackMemoryCodec.decodeFilm(value)?.updatedAtEpochMs
            } else {
                AudioTrackMemoryCodec.decodeShow(value)?.updatedAtEpochMs
            }
            // An unreadable record is the first to go: it was never going to be recalled.
            key.name to (updated ?: -1L)
        }
        AudioTrackMemoryPolicy.evicted(records, maximum)?.let { preferences.remove(stringPreferencesKey(it)) }
    }

    private companion object {
        const val FILM_PREFIX = "film_"
        const val SHOW_PREFIX = "show_"
        const val MAX_WRITE_ATTEMPTS = 3
        const val WRITE_RETRY_DELAY_MS = 100L
    }
}

/** What the store remembers for this cast, read without waiting; Loading reads as nothing. */
internal fun rememberedAudioTrack(
    state: AudioTrackMemoryState,
    fingerprint: String,
    showKey: String?,
): Pair<AudioTrackFilmRecord?, AudioTrackShowRecord?> {
    val ready = state as? AudioTrackMemoryState.Ready ?: return null to null
    return ready.films[fingerprint] to showKey?.let { ready.shows[it] }
}
