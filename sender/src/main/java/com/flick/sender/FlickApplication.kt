package com.flick.sender

import android.app.Application
import com.flick.sender.logs.PhoneLogs
import com.flick.sender.media.releaseInheritedUriGrants
import com.flick.sender.media.releaseRetiredSubtitleFolder
import com.flick.sender.net.ApiKeys
import com.flick.sender.net.CastCoordinator
import com.flick.sender.net.FilmDetailsStore
import com.flick.sender.net.FilmPosters
import com.flick.sender.util.IncidentJournal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class FlickApplication : Application() {
    /**
     * Deliberately carries no CoroutineExceptionHandler. The library load, the
     * subtitle job, frame collection and every pairing job run here, so a handler at
     * this level would decide the fate of all of them at once and hide genuine
     * defects behind a UI that reports something milder. Containment belongs to the
     * coroutine that can classify its own failure — see ControlClient's transport
     * handler, which is why it is attached at the `launch` and not here.
     */
    val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    lateinit var coordinator: CastCoordinator
        private set
    override fun onCreate() {
        super.onCreate()
        ApiKeys.install(applicationContext)
        // Next, so the platform's loader thread has the most head start on the poster cache
        // the library's first tiles read in composition.
        FilmPosters.warm(applicationContext)
        IncidentJournal.install(applicationContext)
        PhoneLogs.install(applicationContext)
        IncidentJournal.record(
            "process_start",
            "release" to !BuildConfig.DEBUG,
            "tmdb_key" to ApiKeys.tmdbSource.label,
            "subtitles_key" to ApiKeys.openSubtitlesSource.label,
        )
        coordinator = CastCoordinator(applicationContext, applicationScope)
        // A process started by anything, including the self-check alarm after a death, re-arms it.
        coordinator.onProcessStart()
        // Here rather than on the one screen that knows about it: the grant a retired
        // subtitles source took is invisible from every surface, so no surface can be the
        // thing that expires it. This scope is Main.immediate, so the call runs inline only
        // as far as its own `withContext(Dispatchers.IO)` — nothing it does is on the path
        // to the first frame, and nothing waits for it.
        applicationScope.launch { releaseRetiredSubtitleFolder(applicationContext) }
        // The same objection, once per subtitle the user has ever picked. Its own launch
        // rather than a second call inside the one above: this scope's SupervisorJob
        // isolates its direct children only, so sharing a coroutine would let either
        // failure take the other's work down with it.
        applicationScope.launch { releaseInheritedUriGrants(applicationContext) }
        // The detail page reads this cache on its first frame, while the card is in flight.
        FilmDetailsStore.warm(applicationContext)
    }
}
