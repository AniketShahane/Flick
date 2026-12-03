package com.flick.sender.media

/** Where an episode sits in its show, as its file's name says: season 0 is TMDB's specials. */
data class EpisodeMark(val season: Int, val episode: Int)

/**
 * What the synopsis card says, line by line. [year] is a film's or show's date line; an
 * episode has [episode] in that seat instead. [title] is the film's or show's own name, so it
 * always matches the poster the card is drawn from; [episodeName] sits under it. [episodeOwn]
 * is whether [overview] is the episode's own premise rather than its show's.
 */
data class Synopsis(
    val year: Int?,
    val episode: EpisodeMark?,
    val title: String,
    val episodeName: String?,
    val overview: String,
    val tagline: String?,
    val episodeOwn: Boolean,
)

/**
 * Which premise the card reads. Pure, so an episode TMDB knows only half of, a placeholder
 * name or a show with nothing to say is a JVM test and not a guess.
 *
 * A file whose name carries a season and an episode is read as that episode: its own premise
 * when TMDB has one, else its show's, so the card is never emptier than it was. Its show's
 * tagline only travels with its show's premise; under an episode's own it would be the show's
 * advertising, not the episode's story.
 */
object SynopsisContent {
    /**
     * Null when there is nothing to read: no premise for the episode or its show, or for the
     * film. [episodeName] and [episodeOverview] are TMDB's for this episode, when known.
     */
    fun of(
        title: String,
        details: FilmDetails?,
        season: Int?,
        episode: Int?,
        episodeName: String?,
        episodeOverview: String?,
    ): Synopsis? {
        val mark = if (season != null && episode != null) EpisodeMark(season, episode) else null
        val showOverview = details?.overview.collapse()
        if (mark == null) {
            return showOverview?.let { Synopsis(details?.year, null, title, null, it, details?.tagline.collapse(), episodeOwn = false) }
        }
        val name = episodeName.collapse()?.takeUnless { isPlaceholderName(it) || sameName(it, title) }
        val own = episodeOverview.collapse()
        val overview = own ?: showOverview ?: return null
        return Synopsis(
            year = null,
            episode = mark,
            title = title,
            episodeName = name,
            overview = overview,
            tagline = if (own == null) details?.tagline.collapse() else null,
            episodeOwn = own != null,
        )
    }

    /**
     * TMDB's stand-in for an episode nobody has named in this language ("Episode 4"), and the
     * scheduling placeholders. They say nothing the card's season and episode line does not.
     */
    fun isPlaceholderName(name: String): Boolean = Placeholder.matches(name.trim())

    // A pilot named after its show would read as the title twice.
    private fun sameName(name: String, title: String): Boolean {
        val folded = FoldedText.fold(name)
        return folded.isNotEmpty() && folded == FoldedText.fold(title)
    }

    /** Trimmed and single-spaced, or null for absent or blank: TMDB's copy carries stray line breaks. */
    private fun String?.collapse(): String? = this?.trim()?.replace(Whitespace, " ")?.takeIf { it.isNotEmpty() }

    private val Whitespace = Regex("\\s+")
    // "Episode 4", and the "Episode #1.4" / "Episode 1x04" stand-ins shows imported from other catalogues carry.
    private val Placeholder = Regex("(?i)(?:episode|ep\\.?)\\s*#?\\s*\\d+(?:[.x]\\d+)?|tba|tbd|to be announced")
}
