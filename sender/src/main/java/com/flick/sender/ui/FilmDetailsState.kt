package com.flick.sender.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.flick.sender.library.LibraryFrames
import com.flick.sender.library.TvSeasons
import com.flick.sender.media.FilmArt
import com.flick.sender.media.FilmDetails
import com.flick.sender.media.FilmPosterPolicy
import com.flick.sender.media.Synopsis
import com.flick.sender.media.SynopsisContent
import com.flick.sender.media.VideoNames
import com.flick.sender.model.MediaItem
import com.flick.sender.net.FilmDetailsStore
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull

/**
 * This file's TMDB synopsis, or null while there are none — the film-art setting
 * is off (it is the user's word on asking TMDB anything), the build has no key, the name is
 * not a title, or TMDB has nothing that matches it. Only a detail page calls this.
 *
 * [art] is what the film's art came from, when it is known, so the synopsis is that same
 * film's — asked of the catalogue it was found in, which for a film-shaped name can be TV.
 */
@Composable
fun MediaItem.rememberFilmDetails(art: FilmArt?): FilmDetails? {
    val enabled = LocalFilmPosters.current && FilmDetailsStore.available
    val context = LocalContext.current.applicationContext
    val tmdbId = art?.tmdbId
    val show = art?.show.takeIf { tmdbId != null }
    val query = remember(name, enabled, show) {
        val parsed = if (enabled) FilmPosterPolicy.queryFor(VideoNames.parse(name)) else null
        if (show != null) parsed?.copy(show = show) else parsed
    }
    // Remembered: a prefs read and a JSON decode are not for every recomposition.
    val stored = remember(query, tmdbId) { query?.let { FilmDetailsStore.cached(context, it, tmdbId) } }
    val details by produceState(initialValue = stored, query, tmdbId) {
        // Re-read on a new key: produceState keeps the previous value across a key change.
        value = stored
        if (query == null) return@produceState
        FilmDetailsStore.details(context, query, tmdbId)?.let { value = it }
    }
    return details?.takeIf { enabled }
}

/** An episode's own name and premise, as far as this page knows them. */
sealed interface EpisodeLookup {
    /** Its season is still being read or asked for, the first time on this page. */
    data object Pending : EpisodeLookup

    /** Settled: either may be null — not an episode, nothing to ask, or TMDB has no such episode. */
    data class Known(val name: String?, val overview: String?) : EpisodeLookup

    companion object {
        val None = Known(null, null)
    }
}

/**
 * The episode this file's name points at — its season and episode — as TMDB tells it, from
 * the show its art was matched to, by id: the same show the page is drawn from, with no second
 * search. The whole season is asked for and kept (`TvSeasons`, shared with the TV's library),
 * so the next episode's page is already known, offline too.
 *
 * [EpisodeLookup.Pending] only until this page's first answer: a lookup that starts again
 * (the art arriving with its id) keeps what was known, so a story already up never empties.
 * A season stored before, however old, answers at once while it is asked again. With nothing
 * stored, the page waits at most [SEASON_WAIT_MS] for TMDB before settling on nothing (the
 * show's premise); an answer that comes later still takes its place.
 */
@Composable
fun MediaItem.rememberEpisodeLookup(art: FilmArt?): EpisodeLookup {
    val enabled = LocalFilmPosters.current && TvSeasons.available
    val context = LocalContext.current.applicationContext
    val parsed = remember(name) { VideoNames.parse(name) }
    val season = parsed.season
    val episode = parsed.episode
    // A show null is an art entry written before the catalogue was recorded: the query's own kind, a show.
    val tvId = art?.takeIf { it.show != false }?.tmdbId
    val asking = enabled && season != null && episode != null && tvId != null
    val lookup = remember(name) { mutableStateOf<EpisodeLookup>(if (asking) EpisodeLookup.Pending else EpisodeLookup.None) }
    LaunchedEffect(name, asking, tvId, season, episode) {
        if (!asking || tvId == null || season == null || episode == null) {
            lookup.value = EpisodeLookup.None
            return@LaunchedEffect
        }
        val stored = TvSeasons.stored(context, tvId, season)
        if (stored != null) lookup.value = known(stored, episode)
        val asked = async { TvSeasons.episodes(context, tvId, season) }
        // One request is bounded only by its 8 s connect and 8 s read timeouts.
        if (withTimeoutOrNull(SEASON_WAIT_MS) { asked.await() } == null && lookup.value == EpisodeLookup.Pending) {
            lookup.value = EpisodeLookup.None
        }
        // Never a stale answer traded for nothing: a failure, or a key refused since, answers null.
        lookup.value = known(asked.await() ?: stored, episode)
    }
    return lookup.value
}

/** Long enough for an ordinary answer, short of a weak link's timeouts keeping the story away. */
private const val SEASON_WAIT_MS = 2_500L

private fun known(episodes: List<LibraryFrames.EpisodeInfo>?, episode: Int): EpisodeLookup.Known {
    val info = episodes?.firstOrNull { it.episode == episode }
    return EpisodeLookup.Known(info?.name, info?.overview)
}

/**
 * What the story card reads for this file, or null while there is nothing to read. [details]
 * is the film's or show's; [title] its own name. For an episode it waits for the episode's
 * season to be read or asked, so the card does not open on the show's premise and then turn
 * into the episode's under the reader.
 */
@Composable
fun MediaItem.rememberSynopsis(art: FilmArt?, details: FilmDetails?, title: String): Synopsis? {
    val lookup = rememberEpisodeLookup(art)
    val parsed = remember(name) { VideoNames.parse(name) }
    return remember(details, lookup, title, parsed) {
        val known = lookup as? EpisodeLookup.Known ?: return@remember null
        SynopsisContent.of(title, details, parsed.season, parsed.episode, known.name, known.overview)
    }
}
