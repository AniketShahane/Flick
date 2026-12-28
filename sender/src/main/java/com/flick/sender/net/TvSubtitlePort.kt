package com.flick.sender.net

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import com.flick.sender.OnlineSubtitleRoutes
import com.flick.sender.R
import com.flick.sender.media.MovieHash
import com.flick.sender.model.MediaItem
import com.flick.sender.util.FlickLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The app half of [TvSubtitleBroker]: the phone's own OpenSubtitles client and the
 * coordinator's cast. [castNow] and [adopt] are the coordinator's, and run on main, the
 * only thread its cast state may be read or changed on.
 */
internal class AppTvSubtitlePort(
    context: Context,
    private val castNow: () -> Pair<TvSubtitleCast, MediaItem>?,
    private val adopt: (TvSubtitleCast, SubtitleFetchOutcome.Ready) -> Boolean,
) : TvSubtitlePort<SubtitleFetchOutcome.Ready> {
    private val appContext = context.applicationContext
    private val lock = Any()
    private var client: OpenSubtitlesClient? = null

    private val languageList: List<TvSubtitleLanguage> by lazy {
        val names = appContext.resources.getStringArray(R.array.subs_online_language_names)
        OpenSubtitlesLanguage.entries.map { TvSubtitleLanguage(it.code, names.getOrNull(it.ordinal) ?: it.code) }
    }

    private fun client(): OpenSubtitlesClient = synchronized(lock) {
        client ?: OpenSubtitlesClient(appContext, OpenSubtitlesKeyStore()).also { client = it }
    }

    override suspend fun currentCast(): TvSubtitleCast? =
        withContext(Dispatchers.Main.immediate) { castNow()?.first }

    override suspend fun fingerprint(cast: TvSubtitleCast): MovieHash.Fingerprint? {
        val item = withContext(Dispatchers.Main.immediate) {
            castNow()?.takeIf { it.first.castId == cast.castId }?.second
        } ?: return null
        return MovieHash.of(appContext, item.uri, item.sizeBytes)
    }

    override suspend fun search(query: TvSubtitleQuery): SubtitleSearchOutcome = client().search(
        query = query.query,
        year = query.year,
        season = query.season,
        episode = query.episode,
        movieFingerprint = query.fingerprint,
        language = query.language,
        via = SubtitleLoads.VIA_TV,
    )

    override suspend fun download(subtitle: OnlineSubtitle): TvSubtitleDownload<SubtitleFetchOutcome.Ready> =
        when (val outcome = client().download(subtitle, SubtitleLoads.VIA_TV)) {
            is SubtitleFetchOutcome.Ready ->
                TvSubtitleDownload.Ready(outcome, outcome.language, outcome.quota?.remaining)
            else -> TvSubtitleDownload.Failed(TvSubtitleStatus.of(outcome))
        }

    override suspend fun attach(cast: TvSubtitleCast, file: SubtitleFetchOutcome.Ready): Boolean =
        withContext(Dispatchers.Main.immediate) { adopt(cast, file) }

    override fun languages(): List<TvSubtitleLanguage> = languageList

    override fun release() {
        val retired = synchronized(lock) { client.also { client = null } }
        retired?.close()
    }
}

/** Builds the broker the media server's `/o/` routes answer from. */
internal fun tvSubtitleRoutes(broker: TvSubtitleBroker<*>): OnlineSubtitleRoutes = object : OnlineSubtitleRoutes {
    override suspend fun search(videoToken: String, servedUri: Uri, lang: String?): String =
        broker.search(videoToken, servedUri.toString(), lang)

    override suspend fun fetch(videoToken: String, servedUri: Uri, id: String?): String =
        broker.fetch(videoToken, servedUri.toString(), id)
}

internal fun appTvSubtitleBroker(port: AppTvSubtitlePort): TvSubtitleBroker<SubtitleFetchOutcome.Ready> =
    TvSubtitleBroker(
        port = port,
        clockMs = SystemClock::elapsedRealtime,
        log = { FlickLog.i("subtitle", it) },
    )
