package com.flick.receiver

import android.annotation.SuppressLint
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.core.view.OneShotPreDrawListener
import com.flick.receiver.net.NsdAdvertiser
import com.flick.receiver.player.DecoderWarmup
import com.flick.receiver.ui.theme.warmBundledTypefaces
import com.flick.receiver.update.UpdateFiles
import com.flick.receiver.util.AppStart
import com.flick.receiver.util.CrashRecorder
import com.flick.receiver.util.FlickLog
import com.flick.receiver.util.IncidentJournal
import com.flick.receiver.util.LocalWindowEntrance
import com.flick.receiver.util.WindowEntrance
import java.io.FileDescriptor
import java.io.PrintWriter

/**
 * Single leanback Activity for the Phase 0 receiver spike. Hosts the entire
 * Compose-for-TV UI (URL entry, Play/Stop, ExoPlayer surface, live debug
 * overlay). Player lifecycle is driven from Compose via [ReceiverApp] using the
 * Activity's Lifecycle, so there is nothing player-related to manage here. The
 * keep-screen-on flag is not set here either: it depends on the cast stage, so
 * [ReceiverApp] applies [com.flick.receiver.util.keepScreenOnWhilePresenting].
 */
class MainActivity : ComponentActivity() {
    private val remoteKeys = TvRemoteKeyDispatcher()
    private val entrance = WindowEntrance()

    // `RestrictedApi` is a false positive on this override, and unavoidable for any
    // app: `dispatchKeyEvent` is `android.app.Activity`'s own public method, but the
    // nearest declaration lint resolves is on `androidx.core.app.ComponentActivity`,
    // whose CLASS — not this member — carries @RestrictTo(LIBRARY_GROUP_PREFIX). We
    // subclass the public `androidx.activity.ComponentActivity`, never that one, and
    // overriding a framework callback and chaining to `super` is the only way to
    // reach the remote before Compose focus dispatch.
    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // TV remote input arrives here before Compose focus dispatch. Custom
        // hidden-chrome D-pad commands stop here; unhandled focus navigation and
        // every dedicated media key continue exactly once to Compose/the system
        // MediaSession route.
        return remoteKeys.dispatch(event) || super.dispatchKeyEvent(event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val createdUptimeMs = SystemClock.uptimeMillis()
        AppStart.entered(AppStart.ACTIVITY)
        IncidentJournal.install(this)
        CrashRecorder.install(this)
        UpdateFiles.sweepOnce(this)
        FlickLog.i(
            "bind",
            "app start version=${BuildConfig.VERSION_NAME} code=${BuildConfig.VERSION_CODE} " +
                "controlV=${NsdAdvertiser.PROTOCOL_VERSION} wireCaps=array",
        )
        // Started before setContent and off the main thread so it races composition
        // rather than joining it: the bundled faces are Blocking by design, and this
        // is the only way their parse cost leaves the first measure. See
        // [warmBundledTypefaces] — a daemon thread because losing the race is the
        // ordinary outcome on a cold start and costs nothing.
        Thread({ warmBundledTypefaces(applicationContext) }, "flick-font-warm")
            .apply { isDaemon = true }
            .start()
        DecoderWarmup.startOnce()

        setContent {
            CompositionLocalProvider(LocalWindowEntrance provides entrance) {
                ReceiverApp(window = window, remoteKeys = remoteKeys)
            }
        }
        OneShotPreDrawListener.add(window.decorView) { AppStart.onFirstFrame(createdUptimeMs) }
    }

    override fun onStart() {
        super.onStart()
        entrance.onStart()
    }

    override fun onEnterAnimationComplete() {
        super.onEnterAnimationComplete()
        FlickLog.i("stage", "window entered")
        entrance.onEnterAnimationComplete()
    }

    override fun onStop() {
        entrance.onStop()
        super.onStop()
    }

    /** `adb shell dumpsys activity top` prints the incident journal, release builds included. */
    override fun dump(prefix: String, fd: FileDescriptor?, writer: PrintWriter, args: Array<out String>?) {
        super.dump(prefix, fd, writer, args)
        // The platform's own `--autofill`-style requests are answered by super alone.
        if (args?.firstOrNull()?.startsWith("--") == true) return
        IncidentJournal.dump(writer)
    }
}
