package com.flick.sender

import android.app.Activity
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.flick.sender.media.releaseInheritedUriGrants
import com.flick.sender.media.releaseRetiredSubtitleFolder
import com.flick.sender.net.ApiKeys
import com.flick.sender.net.CastCoordinator
import com.flick.sender.net.FilmDetailsStore
import com.flick.sender.net.FilmPosters
import com.flick.sender.ui.components.HiddenUiTrimTimer
import com.flick.sender.ui.components.trimVideoImageMemory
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
        IncidentJournal.record("process_start", "release" to !BuildConfig.DEBUG)
        coordinator = CastCoordinator(applicationContext, applicationScope)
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
        watchHiddenUi()
    }

    /**
     * A foreground service — a cast, or the TV library's ready mode, on by default — keeps this
     * process alive for hours with no screen showing, and with it up to 96 MB of decoded art
     * that Coil would only drop at TRIM_MEMORY_BACKGROUND, which such a process is rarely sent.
     */
    private fun watchHiddenUi() {
        val main = Handler(Looper.getMainLooper())
        val timer = HiddenUiTrimTimer(
            post = { task, delayMs -> main.postDelayed(task, delayMs) },
            cancel = { task -> main.removeCallbacks(task) },
            trim = ::trimVideoImageMemory,
        )
        registerComponentCallbacks(object : ComponentCallbacks2 {
            override fun onTrimMemory(level: Int) = timer.onTrimMemory(level)
            override fun onConfigurationChanged(newConfig: Configuration) = Unit
            @Deprecated("Deprecated in Java")
            override fun onLowMemory() = Unit
        })
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) = timer.onUiStarted()
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) =
                timer.onUiStopped(activity.isChangingConfigurations)
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }
}
