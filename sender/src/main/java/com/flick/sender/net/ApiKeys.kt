package com.flick.sender.net

import android.content.Context
import com.flick.sender.BuildConfig
import com.flick.sender.util.FlickLog

/**
 * A build from GitHub Releases can carry no TMDB or OpenSubtitles key (docs/design/phone-updates.md
 * §7), so a key an earlier build brought is kept and used by later keyless builds.
 */
object ApiKeyPolicy {
    /** This build's own key when it has one, else the stored one. */
    fun resolve(bundled: String, stored: String?): String = bundled.trim().ifEmpty { stored?.trim().orEmpty() }

    /** What to write, or null to leave the stored value alone. An empty bundled key never erases one. */
    fun toStore(bundled: String, stored: String?): String? = bundled.trim().takeIf { it.isNotEmpty() && it != stored }

    /** Where [resolve]'s answer came from: what a log may say about a key. */
    fun source(bundled: String, stored: String?): ApiKeyOrigin = when {
        bundled.isNotBlank() -> ApiKeyOrigin.BUNDLED
        !stored.isNullOrBlank() -> ApiKeyOrigin.STORED
        else -> ApiKeyOrigin.NONE
    }
}

enum class ApiKeyOrigin(val label: String) { BUNDLED("bundled"), STORED("stored"), NONE("none") }

object ApiKeys {
    /** Excluded from backup and device transfer. */
    private const val PREFS = "flick_api_keys"
    private const val KEY_TMDB = "tmdb"
    private const val KEY_OPENSUBTITLES = "opensubtitles"

    @Volatile var tmdb: String = BuildConfig.TMDB_API_KEY.trim()
        private set

    @Volatile var openSubtitles: String = BuildConfig.OPENSUBTITLES_API_KEY.trim()
        private set

    @Volatile var tmdbSource: ApiKeyOrigin = ApiKeyPolicy.source(BuildConfig.TMDB_API_KEY, null)
        private set

    @Volatile var openSubtitlesSource: ApiKeyOrigin = ApiKeyPolicy.source(BuildConfig.OPENSUBTITLES_API_KEY, null)
        private set

    /** Before anything reads a key: FilmPosters reads one as it warms. */
    fun install(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val storedTmdb = prefs.getString(KEY_TMDB, null)
        val storedOpenSubtitles = prefs.getString(KEY_OPENSUBTITLES, null)
        val edit = prefs.edit()
        var changed = false
        ApiKeyPolicy.toStore(BuildConfig.TMDB_API_KEY, storedTmdb)?.let { edit.putString(KEY_TMDB, it); changed = true }
        ApiKeyPolicy.toStore(BuildConfig.OPENSUBTITLES_API_KEY, storedOpenSubtitles)?.let {
            edit.putString(KEY_OPENSUBTITLES, it)
            changed = true
        }
        // Durable: a GitHub build installed next can no longer bring the key back.
        if (changed) edit.commit()
        tmdb = ApiKeyPolicy.resolve(BuildConfig.TMDB_API_KEY, storedTmdb)
        openSubtitles = ApiKeyPolicy.resolve(BuildConfig.OPENSUBTITLES_API_KEY, storedOpenSubtitles)
        tmdbSource = ApiKeyPolicy.source(BuildConfig.TMDB_API_KEY, storedTmdb)
        openSubtitlesSource = ApiKeyPolicy.source(BuildConfig.OPENSUBTITLES_API_KEY, storedOpenSubtitles)
        // Info, which a release build keeps: with no key, posters and online subtitles are off
        // and nothing else in the log says why.
        FlickLog.i("keys", "tmdb=${tmdbSource.label} opensubtitles=${openSubtitlesSource.label}")
    }
}
