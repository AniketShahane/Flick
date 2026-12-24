package com.flick.receiver

import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color as AndroidColor
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.TypedValue
import android.view.KeyEvent as AndroidKeyEvent
import android.view.LayoutInflater
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.accessibility.CaptioningManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.res.ResourcesCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.Player
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.tv.material3.Text
import com.flick.receiver.library.CreditsLeadPrefs
import com.flick.receiver.library.KnockAddressBook
import com.flick.receiver.library.KnockAddressPrefs
import com.flick.receiver.library.KnockPolicy
import com.flick.receiver.library.KnockTimes
import com.flick.receiver.library.LibraryLink
import com.flick.receiver.library.LibraryPrefs
import com.flick.receiver.library.LibraryServer
import com.flick.receiver.library.SocketKnockTransport
import com.flick.receiver.library.TvDoorbell
import com.flick.receiver.library.TvLibrary
import com.flick.receiver.library.decodeLibraryThumbnail
import com.flick.receiver.logs.LogsServer
import com.flick.receiver.logs.ReceiverLogsHost
import com.flick.receiver.net.ControlPortStore
import com.flick.receiver.net.ControlServer
import com.flick.receiver.net.DirectLinkReset
import com.flick.receiver.net.KnockLinkRepair
import com.flick.receiver.net.LanAddress
import com.flick.receiver.net.LanBindingMonitor
import com.flick.receiver.net.LanBlipPolicy
import com.flick.receiver.net.LanBlipVerdict
import com.flick.receiver.net.MidFilmLinkGuard
import com.flick.receiver.net.NsdAdvertiser
import com.flick.receiver.net.PairingManager
import com.flick.receiver.net.PairingSurface
import com.flick.receiver.net.pairNetworkFace
import com.flick.receiver.net.ReceiverBindingGate
import com.flick.receiver.net.WifiAssociationMonitor
import com.flick.receiver.net.controlPortTier
import com.flick.receiver.player.BAND_NOTICE_MS
import com.flick.receiver.player.BandNotice
import com.flick.receiver.player.BandNoticePhase
import com.flick.receiver.player.DiagnosticsSnapshot
import com.flick.receiver.player.HdrType
import com.flick.receiver.player.ORIENTATION_HINT_MS
import com.flick.receiver.player.OrientationHintPhase
import com.flick.receiver.player.PlaybackFrame
import com.flick.receiver.player.PlaybackPhase
import com.flick.receiver.player.PictureColour
import com.flick.receiver.player.PlayerController
import com.flick.receiver.player.SILENT_AUDIO_NOTICE_MS
import com.flick.receiver.player.SUBTITLE_GLYPH_BACKGROUND_ALPHA
import com.flick.receiver.player.SUBTITLE_WINDOW_ALPHA
import com.flick.receiver.player.SilentAudioNoticePhase
import com.flick.receiver.player.SubtitleTrackInfo
import com.flick.receiver.player.SurfaceTurn
import com.flick.receiver.player.ThroughputHistory
import com.flick.receiver.player.ThroughputSnapshot
import com.flick.receiver.player.TurnNote
import com.flick.receiver.player.bandNoticePhase
import com.flick.receiver.player.orientationHintPhase
import com.flick.receiver.player.pendingBandNotice
import com.flick.receiver.player.reducedSubtitleTextSizeSp
import com.flick.receiver.player.silentAudioNoticePhase
import com.flick.receiver.player.surfaceTurnTransform
import com.flick.receiver.session.MediaStage
import com.flick.receiver.session.ReceiverErrorFace
import com.flick.receiver.session.ResumePointPrefs
import com.flick.receiver.session.ResumePoints
import com.flick.receiver.session.SessionController
import com.flick.receiver.subtitles.OnlineSubtitleSearch
import com.flick.receiver.subtitles.PhoneOnlineSubtitleSource
import com.flick.receiver.subtitles.SubtitleLanguagePrefs
import com.flick.receiver.summon.ForegroundSummoner
import com.flick.receiver.summon.SummonPolicy
import com.flick.receiver.ui.components.FilmDimReading
import com.flick.receiver.ui.components.FilmSnapshots
import com.flick.receiver.ui.components.FilmStaging
import com.flick.receiver.ui.components.SNAPSHOT_HDR
import com.flick.receiver.ui.components.FlickLoader
import com.flick.receiver.ui.components.GlassPanel
import com.flick.receiver.ui.components.GlassPanelTone
import com.flick.receiver.ui.components.HouseLights
import com.flick.receiver.ui.components.awaitFramesFlowing
import com.flick.receiver.ui.components.LocalShellRetained
import com.flick.receiver.ui.components.RateSample
import com.flick.receiver.ui.components.RETAINED_SHELL_LIMIT_MS
import com.flick.receiver.ui.components.REVEAL_SETTLE_FALLBACK_MS
import com.flick.receiver.ui.components.ShellGate
import com.flick.receiver.ui.components.freshRevealRate
import com.flick.receiver.ui.components.houseStageFor
import com.flick.receiver.ui.components.rememberDisplayCadence
import com.flick.receiver.ui.components.standbySurfaceInteractive
import com.flick.receiver.ui.library.LibraryScreen
import com.flick.receiver.ui.library.UpNextCard
import com.flick.receiver.ui.library.trimLibraryArt
import com.flick.receiver.ui.screens.ErrorScreen
import com.flick.receiver.ui.screens.IdleScreen
import com.flick.receiver.ui.screens.MetricsOverlay
import com.flick.receiver.ui.screens.PairCodePlaceholder
import com.flick.receiver.ui.screens.PairScreen
import com.flick.receiver.ui.screens.PlaybackPanel
import com.flick.receiver.ui.screens.PlaybackScreen
import com.flick.receiver.ui.screens.QualityInfo
import com.flick.receiver.ui.screens.SettingsScreen
import com.flick.receiver.ui.screens.UpdateOverlay
import com.flick.receiver.ui.screens.SubtitleSize
import com.flick.receiver.ui.screens.VideoResolutionClass
import com.flick.receiver.ui.screens.formatMbps
import com.flick.receiver.ui.screens.rememberDiagnosticsLines
import com.flick.receiver.ui.screens.videoResolutionClass
import com.flick.receiver.ui.screens.videoResolutionLines
import com.flick.receiver.ui.theme.FlickColor
import com.flick.receiver.ui.theme.FlickMotion
import com.flick.receiver.ui.theme.FlickRoom
import com.flick.receiver.ui.theme.FlickTvTheme
import com.flick.receiver.ui.components.RenameLabelDialog
import com.flick.receiver.ui.theme.FlickType
import com.flick.receiver.ui.theme.LocalHouseLit
import com.flick.receiver.ui.theme.LocalReducedMotion
import com.flick.receiver.ui.theme.idleAmbientBackground
import com.flick.receiver.ui.theme.rememberReducedMotion
import com.flick.receiver.ui.theme.rememberTvSafeAreaPadding
import com.flick.receiver.update.AndroidApkInspector
import com.flick.receiver.update.AndroidSelfInstaller
import com.flick.receiver.update.InstallMarkerStore
import com.flick.receiver.update.ReceiverUpdateHost
import com.flick.receiver.update.UpdateFiles
import com.flick.receiver.update.UpdateServer
import com.flick.receiver.update.UpdateUi
import com.flick.receiver.update.runningFacts
import com.flick.receiver.util.FlickLog
import com.flick.receiver.util.IncidentJournal
import com.flick.receiver.util.LocalWindowEntrance
import com.flick.receiver.util.RefreshRateHelper
import com.flick.receiver.util.ScreenWakeHelper
import com.flick.receiver.util.keepScreenOnWhilePresenting
import com.flick.receiver.util.preferredWindowRefreshRate
import com.flick.receiver.util.refreshRateHintDelayMs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

/**
 * The address flow is the real trigger; this only covers an address change that
 * produced no connectivity callback at all. It is deliberately slow — the old
 * 2 s poll was the second half of the rebind-churn loop.
 */
private const val RECONCILE_SAFETY_NET_MS = 10_000L
private const val WIFI_TELEMETRY_PERIOD_MS = 2_000L

/** Surfaces that do not contain the decoded video and may safely crossfade. */
internal enum class StandbySurface { Pair, PairSuccess, Idle, Settings }

private sealed interface RenameTarget {
    val currentName: String

    data class Tv(override val currentName: String) : RenameTarget
    data class Phone(val keyId: String, override val currentName: String) : RenameTarget
}

/**
 * Which standby surface the router puts on screen — one decision, read both by the
 * router itself and by [pairingSurfaceRendered].
 *
 * It is a shared function rather than a `when` inline in the router precisely
 * because a pairing code is only legitimate while the surface that DRAWS one is on
 * screen. Two places deciding that separately is how they come to disagree, and a
 * disagreement here is a live code nobody can see.
 *
 * Settings outranks Pair, which is why opening it from the pair screen has to take
 * the code down. A sealed surface routes to Pair at ANY paired count: with no
 * phones the `pairedCount` arm would have caught it anyway; with phones it would
 * not, and the TV would drop to Idle having silently stopped accepting codes —
 * which is the one thing the ceiling must never look like.
 *
 * A pending confirmation routes to Pair at any paired count for the same reason and
 * a sharper one: "Pair another phone" from Idle opens a code with phones already
 * stored, so without this arm the prompt would be asked of a screen that is not
 * drawing it — an unanswerable question that could only ever expire, which is the
 * one shape a physical-presence gate must never take.
 */
internal fun standbySurfaceFor(
    showSettings: Boolean,
    surface: PairingSurface,
    pairedCount: Int,
): StandbySurface = when {
    showSettings -> StandbySurface.Settings
    surface is PairingSurface.Open ||
        surface is PairingSurface.Locked ||
        surface is PairingSurface.Sealed ||
        surface is PairingSurface.Confirming ||
        pairedCount == 0 -> StandbySurface.Pair
    surface is PairingSurface.Success -> StandbySurface.PairSuccess
    else -> StandbySurface.Idle
}

/**
 * Whether the surface that RENDERS a pairing code is the one on screen. This is the
 * single fact `PairingManager` cannot see for itself, and it is what decides whether
 * the app returning to the foreground may ask it for a code.
 *
 * `PairingManager.onForeground` used to decide that alone, from the paired count —
 * a TV with nothing paired is a TV showing the pair screen. It is not always. The
 * pair screen is the only route into Settings on a factory-fresh TV, [showSettings]
 * is composition state that survives a stop/start, and Settings outranks Pair above.
 * A screensaver over an idle Settings screen therefore resumed the app holding a
 * live, rotating code with neither the digits nor the QR anywhere on screen, while
 * the owner believed pairing was closed.
 *
 * Two other shapes were weighed. Gating the CALL SITE on [showSettings] shuts this
 * instance but leaves the manager still guessing at what is on screen for whoever
 * calls it next. Driving the surface from composition instead — a code open for
 * exactly as long as the pair screen is drawn — inverts the two places that
 * deliberately close a surface the pair screen is still drawing: Back over an Open
 * code, and the trip into Settings, both of which would immediately be undone. So
 * the decision is the renderer's and the trigger stays the lifecycle's: this asks
 * [standbySurfaceFor], the router's own answer, and hands it to the manager.
 *
 * [stage] is a parameter because standby surfaces render only under
 * [MediaStage.None]: a cast on screen draws no code whatever the router would
 * otherwise have chosen.
 */
internal fun pairingSurfaceRendered(
    stage: MediaStage,
    showSettings: Boolean,
    surface: PairingSurface,
    pairedCount: Int,
): Boolean = stage is MediaStage.None &&
    standbySurfaceFor(showSettings, surface, pairedCount) == StandbySurface.Pair

/**
 * A standby surface plus the values its screen must keep drawing while it leaves.
 *
 * `AnimatedContent` recomposes the OUTGOING subtree against live state, so a pair
 * screen whose code has just been consumed would flip to its locked "—" halfway
 * through the fade the viewer is still reading. Snapshotting the pair inputs into
 * the transition state freezes the exiting screen on what it was showing.
 *
 * [qrPayload] is in here for the same reason and is now bound to [code]: the v4
 * payload CARRIES the code, so an exiting pair screen that kept re-deriving it
 * would swap its symbol mid-fade for one built against a code that has already
 * been consumed.
 */
private data class StandbyState(
    val surface: StandbySurface,
    val code: String,
    val codeExpiresAtElapsedMs: Long?,
    val qrPayload: String?,
    /**
     * `PairingSurface.Confirming`, snapshotted for the same reason the code is: the
     * prompt resolves the instant someone presses a button, and an exiting pair
     * screen must finish the fade still showing the question it was asking.
     */
    val confirming: PairingSurface.Confirming?,
)

/**
 * Standby surfaces travel a sixth of the axis, not a whole screen: at ten feet a
 * full-width slide reads as a jump cut, while a sixth is unmistakably directional
 * and keeps both surfaces legible through the exchange.
 */
private const val STANDBY_TRAVEL_DIVISOR = 6

/** The pairing confirmation punches in rather than sliding — it is an event, not a place. */
private const val STANDBY_PUNCH_IN_SCALE = 0.92f
private const val STANDBY_PUNCH_OUT_SCALE = 1.04f

/**
 * Whether the Activity-level remote policy is in play at all.
 *
 * An open side panel owns the whole D-pad: it is the only surface on screen with
 * focusables, its rows run horizontally, and nothing on it is a playback gesture.
 * The policy is handed `playbackActive = false` there and consumes nothing, which
 * is what lets Compose route every key inside the panel.
 *
 * There is no longer a volume latch here. Volume's engage-to-adjust mode reads
 * left/right through its own `onKeyEvent` while it holds focus, and horizontal
 * keys only bypass Compose when the scrub bar holds focus — so the two can no
 * longer both claim the same key, and the latch that used to arbitrate them was
 * one more piece of state that could be left set.
 */
internal fun receiverPlaybackGesturesEnabled(
    playbackActive: Boolean,
    panelOpen: Boolean,
): Boolean = playbackActive && !panelOpen

/** The still face the non-video shell shows: standby, or a fault. */
internal sealed interface ShellFace {
    data object Standby : ShellFace
    data class Fault(val face: ReceiverErrorFace, val beforeReady: Boolean) : ShellFace
}

internal fun shellFaceFor(stage: MediaStage): ShellFace? = when (stage) {
    MediaStage.None -> ShellFace.Standby
    is MediaStage.Error -> ShellFace.Fault(stage.face, stage.beforeReady)
    else -> null
}

private enum class ShellKind { Standby, Fault }

private fun ShellFace.kind(): ShellKind = when (this) {
    ShellFace.Standby -> ShellKind.Standby
    is ShellFace.Fault -> ShellKind.Fault
}

/**
 * One face in the shell. [epoch] changes whenever a face returns after a stage
 * without one, so a return to standby composes fresh rather than reviving the face
 * that was left under the curtain.
 */
private data class ShellSlot(
    val face: ShellFace,
    val standby: StandbyState?,
    val epoch: Int,
    val interactive: Boolean,
)

/** Whether the last committed composition was presenting a film. Written only from a SideEffect. */
private class PresentingMemory {
    var wasPresenting = false
}

/**
 * Written only from a SideEffect and ON_STOP, and never observed: the edge frame is detected by
 * comparing it against the live stage, which is what lets the outgoing face be
 * retained on the very frame its stage ends.
 */
private class ShellMemory {
    var lastLiveFace: ShellFace? = null
    var lastStandby: StandbyState? = null
    var epoch = 0
    var retained: ShellSlot? = null

    /**
     * Set at ON_STOP, cleared by the first composition made while started. Frames
     * are paused in between but composition is not, so a transition started then
     * would freeze on its first frame and replay on resume.
     */
    var offstage = false

    /**
     * Rebuilds the shell with no transition; bumped only when the face, its epoch or
     * the standby surface changed while offstage, so an unchanged face keeps its
     * state and focus across a stop/start.
     */
    var shellKey = 0
    var keyedIdentity: Any? = null
}

/** Hoisted so the ordinal↔enum round trip does not allocate on every recomposition. */
private val SUBTITLE_SIZES = SubtitleSize.values()

/**
 * The whole TV app: fixed cinematic dark, D-pad driven. It advertises the control
 * server over NSD, gates pairing, drives the player from control-channel commands,
 * and streams the confirmed position back (~10 Hz around a change, ~1 Hz when steady,
 * every 10 s once a pause or a finished film has sat untouched for a minute,
 * see [com.flick.receiver.net.StateFeedCadence]) — while preserving the
 * hardened media path (pre-flight probe, terminal-stop, hardware-only decode).
 */
@Composable
internal fun ReceiverApp(window: Window, remoteKeys: TvRemoteKeyDispatcher) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val controller = remember { PlayerController(context) }
    val pairing = remember { PairingManager(context) }
    val pairingSnapshot by pairing.snapshot.collectAsState()
    val nsd = remember { NsdAdvertiser(context) }
    val lanMonitor = remember { LanBindingMonitor(context) }
    val wifiAssociations = remember { WifiAssociationMonitor(context) }
    val scope = rememberCoroutineScope()
    val playbackFlow = remember { MutableStateFlow(PlaybackFrame.IDLE) }
    var lifecycleStarted by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }
    val bindingGate = remember { ReceiverBindingGate(lifecycleStarted) }
    var boundHost by remember { mutableStateOf<String?>(null) }
    var boundPort by remember { mutableStateOf(-1) }
    val summoner = remember {
        ForegroundSummoner(
            appContext = context.applicationContext,
            lifecycle = lifecycleOwner.lifecycle,
            scope = scope,
            // A fresh sample, the same one ON_START's reconcile takes, rather than
            // the monitor's cached value: a monitor lagging a wake-time Wi-Fi
            // re-association must not refuse a cast whose socket evidently works.
            addressCurrent = { LanAddress.current() == boundHost },
        )
    }
    val session = remember {
        SessionController(
            controller = controller,
            scope = scope,
            lifecycleStarted = {
                lifecycleStarted
            },
            foreground = summoner,
            directLink = MidFilmLinkGuard(context, controller::mediaStarvedMs, controller::lastMediaByteAtMs),
            resumePoints = ResumePoints(ResumePointPrefs(context)),
        )
    }
    // The TV's remote for the phone's OpenSubtitles search (tv-subtitle-search.md).
    val onlineSubtitles = remember {
        OnlineSubtitleSearch(
            scope = scope,
            source = PhoneOnlineSubtitleSource(),
            store = SubtitleLanguagePrefs(context),
            currentCast = session::activeCastMedia,
        )
    }
    val onlineSubtitleState by onlineSubtitles.state.collectAsState()
    val libraryPrefs = remember { LibraryPrefs(context) }
    var autoplayNext by remember { mutableStateOf(libraryPrefs.autoplayNext) }
    val library = remember {
        TvLibrary(
            // The published snapshot, never a synchronized read of the store: the hub calls
            // this under its own lock — see [TvLibrary].
            labelOf = { keyId -> pairing.snapshot.value.devices.firstOrNull { it.keyId == keyId }?.label },
            autoplayEnabled = { libraryPrefs.autoplayNext },
            decodeThumbnail = ::decodeLibraryThumbnail,
            clock = { android.os.SystemClock.elapsedRealtime() },
            creditsStorage = CreditsLeadPrefs(context),
        )
    }
    val knockBook = remember {
        KnockAddressBook(KnockAddressPrefs(context)).also { book ->
            book.retainOnly(pairing.snapshot.value.devices.mapTo(HashSet()) { it.keyId })
        }
    }
    val libraryServer = remember {
        LibraryServer(
            tvId = { pairing.tvId },
            findKey = { tvId, keyId -> pairing.findKey(tvId, keyId)?.key },
            hub = library,
            knockBook = knockBook,
            knockTimes = KnockTimes.process,
            clock = { android.os.SystemClock.elapsedRealtime() },
            journal = { event, fields -> IncidentJournal.record(event, *fields.toTypedArray()) },
        )
    }
    // Filled right after the control server is built, which needs the update server first.
    val controlServerRef = remember { AtomicReference<ControlServer?>(null) }
    val updateServer = remember {
        if (!BuildConfig.IN_APP_UPDATES) {
            null
        } else {
            UpdateFiles.sweepOnce(context)
            UpdateServer(
                tvId = { pairing.tvId },
                findKey = { tvId, keyId -> pairing.findKey(tvId, keyId)?.key },
                host = ReceiverUpdateHost(context, lifecycleOwner.lifecycle, summoner::requestFrontForUpdate) {
                    controlServerRef.get()?.castActive() == true ||
                        session.stage.let { it is MediaStage.Checking || it is MediaStage.Preparing || it is MediaStage.Active }
                },
                inspector = AndroidApkInspector(context),
                running = { runningFacts(context) },
                installer = AndroidSelfInstaller(context),
                marker = InstallMarkerStore(context),
                scope = scope,
                clock = { android.os.SystemClock.elapsedRealtime() },
            )
        }
    }
    val logsServer = remember {
        LogsServer(
            tvId = { pairing.tvId },
            findKey = { tvId, keyId -> pairing.findKey(tvId, keyId)?.key },
            host = ReceiverLogsHost(context) { pairing.snapshot.value.pairedCount },
            clock = { android.os.SystemClock.elapsedRealtime() },
        )
    }
    val server = remember {
        ControlServer(
            pairing, session, { playbackFlow.value }, library = libraryServer, update = updateServer, logs = logsServer,
        ) { peer, trigger, stillQuiet ->
            DirectLinkReset.watch(context, peer, trigger, stillQuiet)
        }.also(controlServerRef::set)
    }
    // Collected inside the overlay: a progress tick recomposes the card, not this whole shell.
    val updateUi = remember { updateServer?.ui ?: MutableStateFlow<UpdateUi>(UpdateUi.Idle) }
    var updatesAllowed by remember {
        mutableStateOf(BuildConfig.IN_APP_UPDATES && context.packageManager.canRequestPackageInstalls())
    }
    // Re-read on every return to the front: the person may have just changed it in Settings.
    LaunchedEffect(lifecycleOwner) {
        if (!BuildConfig.IN_APP_UPDATES) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            updatesAllowed = context.packageManager.canRequestPackageInstalls()
            if (updatesAllowed && updateServer?.ui?.value == UpdateUi.InstallBlocked) updateServer.dismissNotice()
        }
    }
    val openInstallSettings: () -> Boolean = {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + context.packageName)),
            )
        }.onFailure { FlickLog.w("update", "install settings did not open", it) }.isSuccess
    }
    val doorbell = remember {
        TvDoorbell(
            book = knockBook,
            pairedKeyIds = { pairing.snapshot.value.devices.mapTo(HashSet()) { it.keyId } },
            linkedKeyIds = library::linkedKeyIds,
            keyFor = { keyId -> pairing.findKey(pairing.tvId, keyId)?.key },
            tvId = { pairing.tvId },
            // The address the control server binds: the knock leaves from the same LAN.
            localHost = LanAddress::current,
            // Its own pool: a LAN search parks up to SEARCH_CONCURRENCY threads in connects.
            transport = SocketKnockTransport(io = Dispatchers.IO.limitedParallelism(KnockPolicy.SEARCH_CONCURRENCY + 2)),
            clock = { android.os.SystemClock.elapsedRealtime() },
            scope = scope,
            times = KnockTimes.process,
            journal = { event, fields -> IncidentJournal.record(event, *fields.toTypedArray()) },
            repair = { host ->
                KnockLinkRepair.run(context, host) {
                    KnockLinkRepair.blocker(
                        server.castActive(), controller.lastMediaByteAtMs(), android.os.SystemClock.elapsedRealtime(),
                    )
                }
            },
            controllerKeyId = server::controllerKeyId,
            castActive = server::castActive,
            lanPrefix = { host -> LanAddress.prefixLength(context, host) },
        ).also { doorbell -> libraryServer.onControlLinked = doorbell::onControlLinked }
    }
    val doorbellReason by doorbell.unansweredReason.collectAsState()
    val doorbellFace by doorbell.face.collectAsState()
    val libraryState = library.state.collectAsState()
    LaunchedEffect(doorbell) {
        library.links.collect { doorbell.onLinkChanged(it.anyLinked, it.lost) }
    }
    // Knocks only while STARTED: a stop cancels any knock still out.
    LaunchedEffect(doorbell, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            doorbell.onStarted()
            // A socket that went quiet while the TV slept must not hold the start's knock off.
            libraryServer.verifyQuiet()
            try {
                awaitCancellation()
            } finally {
                doorbell.onStopped()
            }
        }
    }
    val upNextOffer by library.upNext.collectAsState()
    val portStore = remember { ControlPortStore(context) }
    val activity = LocalActivity.current
    val summonArmed by summoner.armed.collectAsState()
    val summonIdleMayRest by summoner.idleMayRest.collectAsState()
    val openRow by summoner.row.collectAsState()
    // What the TV advertised at its last ON_STOP or background change, cleared at
    // ON_START. Null while started.
    var stoppedAdvert by remember { mutableStateOf<String?>(null) }
    // The address the reconcile last RESOLVED, which is not the address it managed to
    // bind — see [pairNetworkFace].
    var lanHost by remember { mutableStateOf<String?>(null) }
    var anyIpv4 by remember { mutableStateOf(false) }
    // Bind health, surfaced low-emphasis on the pair screen so a stale port is
    // visually distinguishable from a wrong code.
    var bindAtMs by remember { mutableStateOf(0L) }
    var bindUptimeSec by remember { mutableStateOf(0L) }
    var rebindCount by remember { mutableStateOf(0) }
    var lastTeardown by remember { mutableStateOf<String?>(null) }
    var showDiagnostics by remember { mutableStateOf(false) }
    var tvName by remember { mutableStateOf(pairing.tvName) }
    var renameTarget by remember { mutableStateOf<RenameTarget?>(null) }
    // Pair-screen rename temporarily closes the authorization surface so neither
    // its live code nor a confirmation can be hidden under the keyboard dialog.
    var reopenPairingAfterRename by remember { mutableStateOf(false) }
    // The last Resume press this TV could not write. Cleared when the seal actually
    // lifts, so the notice never outlives the state it describes.
    var resumeFailed by remember { mutableStateOf(false) }
    var snapshot by remember { mutableStateOf(DiagnosticsSnapshot.EMPTY) }
    var rateSample by remember { mutableStateOf<RateSample?>(null) }
    // Fed from the existing ~2 Hz diagnostics arm below — the histogram never
    // adds a timer of its own.
    val throughputHistory = remember { ThroughputHistory() }
    var throughput by remember { mutableStateOf(ThroughputSnapshot.EMPTY) }
    var subtitleTracks by remember { mutableStateOf<List<SubtitleTrackInfo>>(emptyList()) }
    // Ordinal rather than the enum itself so the saver never has to reflect on it.
    var subtitleSizeOrdinal by rememberSaveable { mutableStateOf(SubtitleSize.Medium.ordinal) }
    val subtitleSize = SUBTITLE_SIZES[subtitleSizeOrdinal.coerceIn(0, SUBTITLE_SIZES.lastIndex)]
    // Bridges the Compose choice to the detached PlayerView's SubtitleView, which
    // lives outside composition.
    val subtitleSizePreference = remember { SubtitleSizePreference() }
    var playerView by remember { mutableStateOf<PlayerView?>(null) }
    val filmStaging = remember { FilmStaging() }
    // The window's copies of the film: the whole frame, shrunk, without ever transforming
    // the film's own view. Dolby Vision is never copied: its picture is in the display's
    // video layer, and a readback is not its colours.
    val filmSnapshots = remember {
        FilmSnapshots(
            frame = { playerView },
            video = { playerView?.videoSurfaceView },
            refusal = {
                when (controller.pictureColourNow()) {
                    PictureColour.DolbyVision -> "dolbyVision"
                    PictureColour.Hdr -> if (SNAPSHOT_HDR) null else "hdr"
                    PictureColour.Sdr -> null
                }
            },
            hdr = { controller.pictureColourNow() == PictureColour.Hdr },
        )
    }

    var showSettings by remember { mutableStateOf(false) }
    // Whether leaving Settings owes the viewer a pairing code back.
    //
    // Settings outranks Pair in the surface router below, so opening it from the
    // pair screen has to take the code DOWN — a code left open while Settings is
    // on top would be live, rotating and accepting attempts with nothing on screen
    // rendering it, which is exactly the state `PairingManager.closeSurface`
    // exists to refuse. This latch is what makes that trip reversible: the viewer
    // asked for a code, and coming back must return them to it rather than to Idle.
    var reopenPairingOnExit by remember { mutableStateOf(false) }
    var metricsEnabled by rememberSaveable { mutableStateOf(false) }
    var showQuality by remember { mutableStateOf(false) }
    /** Whether this cast has already had its one orientation hint. */
    var orientationHintShown by remember { mutableStateOf(false) }
    /** Whether this cast has already had its one silent-audio notice. */
    var silentAudioNoticeShown by remember { mutableStateOf(false) }
    /** The band's event notices this cast has already given; each is spent once. */
    var bandNoticesShown by remember { mutableStateOf(emptySet<BandNotice>()) }
    var chromeVisible by remember { mutableStateOf(true) }
    var openPanel by remember { mutableStateOf(PlaybackPanel.None) }
    // The scrub bar's focus is what promotes physical left/right from a focus move
    // to a seek. It is read at the Activity boundary, so it is owned here rather
    // than inside the chrome that draws it.
    var scrubFocused by remember { mutableStateOf(false) }
    var capturedRemoteButton by remember { mutableStateOf<TvRemoteButton?>(null) }
    var remoteSeekDeltaMs by remember { mutableStateOf<Long?>(null) }
    var remoteSeekSpeedLevel by remember { mutableStateOf(1) }
    var remoteSeekHeld by remember { mutableStateOf(false) }
    var remoteSeekGestureActive by remember { mutableStateOf(false) }
    var remoteSeekVisible by remember { mutableStateOf(false) }


    val playFocus = remember { FocusRequester() }
    // Holds D-pad focus while the transport chrome is hidden, so the remote never
    // goes dead (no focusable → key events would otherwise be unrouted).
    val rootFocus = remember { FocusRequester() }

    val cadence = rememberDisplayCadence(window)
    val presentingMemory = remember { PresentingMemory() }
    // Any key-down ends a stage's resync wait; the key itself is dispatched as normal.
    val houseKeys = remember { MutableSharedFlow<Unit>(extraBufferCapacity = 1) }
    // Read here because this sits above FlickTvTheme, where LocalReducedMotion is not provided.
    val shellReducedMotion = rememberReducedMotion()
    val shellMemory = remember { ShellMemory() }
    val filmDimReading = remember { FilmDimReading() }
    var shellRelease by remember { mutableIntStateOf(0) }
    var pictureUpEpoch by remember { mutableIntStateOf(0) }
    var pictureSettledCastId by remember { mutableStateOf<String?>(null) }

    // Player lifecycle: restore a backgrounded film on ON_START, release decoder on ON_STOP,
    // terminal release + control server + NSD teardown on dispose (no leaks).
    DisposableEffect(lifecycleOwner) {
        lanMonitor.start()
        // Scoped to the composition rather than to STARTED, like the LAN monitor
        // beside it: the registration is passive, so listening through a
        // screensaver costs nothing and covers the hours that matter most. It
        // still dies with the Activity, and the only Service is the opt-in "Open
        // when you cast" one — with that off, a TV in standby records no
        // association at all.
        wifiAssociations.start()
        summoner.start()
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    // First: it clears the background latch before anything below
                    // can read a stale one.
                    summoner.onForeground()
                    // A summoned cast is mid-flight when this ON_START lands, and
                    // re-registering a `ready` the TV already advertised would
                    // churn NSD under it. `nsd.advertising` still re-arms a retry
                    // ladder that gave up while stopped.
                    val advertisedReady = stoppedAdvert == NsdAdvertiser.STATE_READY && nsd.advertising
                    stoppedAdvert = null
                    lifecycleStarted = true
                    bindingGate.onForeground()
                    controller.onStart()
                    // Its timers stopped during standby; a lost phone's age is re-read on the clock.
                    library.onPhonesChanged()
                    // A code may only be minted for a screen that draws one. The
                    // live snapshot is read from the manager, not from
                    // `pairingSnapshot`, which is a frame behind this event — the
                    // same reason `leaveSettings` reads it there.
                    val live = pairing.snapshot.value
                    pairing.onForeground(
                        pairingRendered = renameTarget == null && pairingSurfaceRendered(
                            stage = session.stage,
                            showSettings = showSettings,
                            surface = live.surface,
                            pairedCount = live.pairedCount,
                        ),
                    )
                    if (boundPort > 0 && !advertisedReady) {
                        FlickLog.i("nsd", "readvertise trigger=on_start port=$boundPort state=${NsdAdvertiser.STATE_READY}")
                        nsd.register(tvName, boundPort, Build.MODEL ?: "Android TV", NsdAdvertiser.STATE_READY, pairing.tvId)
                    }
                }
                Lifecycle.Event.ON_STOP -> {
                    // Stop reconciliation before it can rebind/advertise a released player.
                    lifecycleStarted = false
                    bindingGate.onBackground()
                    pairing.onBackground()
                    val teardown = session.forceLocalTeardown(leftAs = com.flick.receiver.net.CastFailureCode.TV_BACKGROUNDED)
                    shellMemory.offstage = true
                    // The socket is NOT closed below any more, so this terminal
                    // actually reaches the phone instead of racing the close.
                    teardown.castId?.let { server.sendTerminal(it, com.flick.receiver.net.CastFailureCode.TV_BACKGROUNDED, false, beforeReady = teardown.beforeReady) }
                    summoner.onBackground(castLive = teardown.castId != null, beforeReady = teardown.beforeReady)
                    controller.onStop()
                    // Publish a terminal sample so the phone stops rendering a
                    // healthy, playing, frozen playhead while the decoder is
                    // released and the TV is backgrounded (the state feed keeps
                    // emitting whatever value this flow holds).
                    playbackFlow.value = PlaybackFrame.IDLE
                    // A screensaver, Home press or a system dialog is a visibility
                    // change, not a network event. Tearing the socket down here
                    // rebound a NEW port on every resume, so the number on the pair
                    // screen and every persisted phone-side port died with it.
                    // ReceiverBindingGate only stops rebinding and advertising while
                    // backgrounded; a cast that still arrives is refused by the check
                    // after the probe, or brings Flick forward when the TV is armed.
                    if (boundPort > 0) {
                        lastTeardown = "on_stop"
                        val state = SummonPolicy.stoppedAdvertState(
                            summoner.backgroundReady.value,
                            lanMonitor.address.value == boundHost,
                        )
                        stoppedAdvert = state
                        if (state == NsdAdvertiser.STATE_SLEEPING) {
                            FlickLog.i("nsd", "sleeping trigger=on_stop port=$boundPort")
                        } else {
                            FlickLog.i("nsd", "readvertise trigger=on_stop port=$boundPort state=$state")
                        }
                        nsd.register(tvName, boundPort, Build.MODEL ?: "Android TV", state, pairing.tvId)
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleStarted) controller.onStart()
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            lifecycleStarted = false
            bindingGate.onBackground()
            session.forceLocalTeardown()
            controller.release()
            FlickLog.i("bind", "teardown trigger=dispose")
            server.stopDetached()
            library.shutdown()
            nsd.unregister()
            lanMonitor.stop()
            wifiAssociations.stop()
            summoner.stop(changingConfigurations = activity?.isChangingConfigurations == true)
        }
    }

    // The ON_STOP advert is re-decided while stopped: arming, a latch, the screen
    // or Low Power Standby, and the LAN address all move it. Not frame-bound, so it
    // runs while the composition's frame clock is paused.
    LaunchedEffect(summoner, lanMonitor, lifecycleOwner) {
        combine(
            summoner.backgroundReady,
            lanMonitor.address,
            lifecycleOwner.lifecycle.currentStateFlow,
        ) { ready, address, state -> Triple(ready, address, state) }
            .collect { (ready, address, state) ->
                // The live state as well as the sampled one: an emission queued
                // while stopped can be delivered after ON_START has already run.
                if (state.isAtLeast(Lifecycle.State.STARTED) || lifecycleStarted || boundPort <= 0) return@collect
                val next = SummonPolicy.stoppedAdvertState(ready, address == boundHost)
                if (next == stoppedAdvert) return@collect
                stoppedAdvert = next
                FlickLog.i("nsd", "readvertise trigger=background_change port=$boundPort state=$next")
                nsd.register(tvName, boundPort, Build.MODEL ?: "Android TV", next, pairing.tvId)
            }
    }

    // The single owner of bind state. The LAN monitor only WAKES it — a capability
    // burst on an unchanged address resolves to "same address, do nothing" — and
    // the slow tick is a safety net for an address change that produced no
    // callback at all. repeatOnLifecycle (not a Boolean Compose key) drives it:
    // a false→true round trip between two compositions could otherwise complete
    // the coroutine permanently and leave the TV silently undiscoverable.
    LaunchedEffect(lifecycleOwner, server, lanMonitor) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            suspend fun release(trigger: String, previous: String?) {
                FlickLog.i("bind", "teardown trigger=$trigger prev=${previous ?: "none"}")
                lastTeardown = trigger
                // The phone is told, and told BEFORE the socket that would carry it is
                // stopped — unlike the ON_STOP path above, this teardown used to discard
                // its own result and leave the phone waiting on a cast nothing would ever
                // resolve. `no_compatible_lan` is already in the sender's inbound
                // allow-list, so no un-updated phone rejects the frame; it reads it as
                // this TV losing its address rather than as the phone having none.
                val teardown = session.forceLocalTeardown()
                teardown.castId?.let {
                    server.sendTerminal(
                        it,
                        com.flick.receiver.net.CastFailureCode.NO_COMPATIBLE_LAN,
                        false,
                        beforeReady = teardown.beforeReady,
                    )
                    session.raiseNetworkChanged(it, teardown.beforeReady)
                }
                server.stop()
                nsd.unregister()
                boundHost = null
                boundPort = -1
            }
            /** True when the control server has just bound or re-listened. */
            suspend fun reconcile(addressMoved: Boolean): Boolean {
                if (!bindingGate.mayBindOrAdvertise()) return false
                var host = withContext(Dispatchers.IO) { LanAddress.current() }
                var blipped = false
                val held = boundHost
                if (host == null && held != null) {
                    // A blip — band steering, a mesh hand-off, a re-key — removes the
                    // address for a second or two and gives the same one back. Releasing
                    // on the first empty sample cost the viewer the film for that.
                    FlickLog.i(
                        "bind",
                        "lan blip wait prev=$held graceMs=${LanBlipPolicy.LAN_BLIP_GRACE_MS} " +
                            "filmGraceMs=${LanBlipPolicy.LAN_BLIP_FILM_GRACE_MS} film=${session.stage is MediaStage.Active}",
                    )
                    val waitStartedMs = android.os.SystemClock.elapsedRealtime()
                    var verdict = LanBlipPolicy.decide(held, host, waitedMs = 0L, filmOnScreen = session.stage is MediaStage.Active)
                    while (verdict == LanBlipVerdict.WAIT) {
                        delay(LanBlipPolicy.LAN_BLIP_RESAMPLE_MS)
                        if (!bindingGate.mayBindOrAdvertise()) return false
                        host = withContext(Dispatchers.IO) { LanAddress.current() }
                        verdict = LanBlipPolicy.decide(
                            held,
                            host,
                            android.os.SystemClock.elapsedRealtime() - waitStartedMs,
                            filmOnScreen = session.stage is MediaStage.Active,
                        )
                    }
                    blipped = true
                    FlickLog.i("bind", "lan blip end verdict=$verdict waitedMs=${android.os.SystemClock.elapsedRealtime() - waitStartedMs}")
                }
                if (host == null) {
                    // Sampled only here, and only because the answer decides which of
                    // two contradictory things the pair screen says: a TV with a
                    // non-site-local address is online and has already taken the advice
                    // the waiting-for-Wi-Fi card gives.
                    lanHost = null
                    anyIpv4 = withContext(Dispatchers.IO) { LanAddress.hasAnyIpv4() }
                    if (boundHost != null) release("no_lan_address", boundHost)
                    return false
                }
                // Recorded BEFORE the bind, and separately from [boundHost]: a bind that
                // fails leaves boundHost null, and folding the two together is what told
                // a TV holding a perfectly good address to connect to its home network.
                lanHost = host
                anyIpv4 = true
                if (host == boundHost) {
                    // Only after the address was seen to move: the platform destroys
                    // sockets bound to an address it removes, so the same address can
                    // come back with nothing listening on it.
                    if ((blipped || addressMoved) && boundPort > 0 && !server.acceptsConnections()) {
                        val port = server.relisten(host, boundPort)
                        FlickLog.i("bind", "relisten host=$host port=$boundPort result=$port")
                        if (port == boundPort) {
                            nsd.register(tvName, port, Build.MODEL ?: "Android TV", NsdAdvertiser.STATE_READY, pairing.tvId)
                            return true
                        }
                        // The port could not be taken back. Fall through to an ordinary
                        // bind on the same address, which walks the candidates and
                        // advertises what it gets. Not [release]: the address is the
                        // same, so a held cast can still be reached by its phone through
                        // the new advertisement.
                        boundHost = null
                        boundPort = -1
                        rebindCount++
                    } else {
                        return false
                    }
                }
                // A new address is a control-loss boundary even when the old
                // address still exists: invalidate the cast before advertising a
                // new endpoint so a stale callback cannot reach a re-bound server.
                if (boundHost != null) {
                    FlickLog.i("bind", "rebind trigger=addr_changed old=$boundHost new=$host")
                    release("addr_changed", boundHost)
                    rebindCount++
                }
                val persisted = portStore.lastPort()
                val port = server.start(host, portStore.candidates())
                if (port <= 0) return false
                portStore.remember(port)
                boundHost = host
                boundPort = port
                bindAtMs = android.os.SystemClock.elapsedRealtime()
                bindUptimeSec = 0L
                FlickLog.i("bind", "started host=$host port=$port tier=${controlPortTier(port, persisted)}")
                nsd.register(
                    serviceName = tvName,
                    port = port,
                    model = Build.MODEL ?: "Android TV",
                    state = NsdAdvertiser.STATE_READY,
                    tvId = pairing.tvId,
                )
                return true
            }
            merge(
                lanMonitor.address.map { true },
                flow { while (true) { emit(false); delay(RECONCILE_SAFETY_NET_MS) } },
            ).collect { addressMoved ->
                val rebound = reconcile(addressMoved)
                doorbell.onServer(bound = boundPort > 0 && boundHost != null, rebound = rebound)
            }
        }
    }

    // ~10 Hz confirmed-position feed + slower diagnostics sampling. Gated on
    // STARTED so nothing polls a released player while backgrounded.
    LaunchedEffect(controller, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            // Off the main thread: the Wi-Fi read is a binder call, and the radio only
            // refreshes RSSI every few seconds anyway. Stops with this feed.
            launch(Dispatchers.IO) {
                while (isActive) {
                    controller.refreshWifiTelemetry()
                    delay(WIFI_TELEMETRY_PERIOD_MS)
                }
            }
            var tick = 0
            while (isActive) {
                val frame = controller.readPlaybackState()
                playbackFlow.value = frame
                session.syncTick(frame.posMs)
                if (frame.phase == PlaybackPhase.Error) session.onFatalPlaybackError()
                // Once a second: the library is synchronized, and the credits lead is in seconds.
                if (tick % 10 == 0 && (frame.phase == PlaybackPhase.Playing || frame.phase == PlaybackPhase.Paused)) {
                    (session.stage as? MediaStage.Active)?.let { library.onCastPosition(it.castId, frame.posMs, frame.durationMs) }
                }
                if (tick % 5 == 0) {
                    snapshot = controller.snapshot()
                    // Tagged in the same tick: the player resets the rate as the
                    // stage turns Preparing, so a reading under a cast's own ID is
                    // never the previous film's.
                    rateSample = RateSample(
                        castId = when (val s = session.stage) {
                            is MediaStage.Preparing -> s.castId
                            is MediaStage.Active -> s.castId
                            else -> null
                        },
                        frameRate = snapshot.frameRate,
                    )
                    // Two ticks per histogram bar, so 40 bars really do span the
                    // 40 s the metrics panel's eyebrow promises.
                    throughputHistory.append(snapshot.bitrateEstimateBps)
                    throughput = throughputHistory.snapshot()
                    // Media3 republishes text tracks as the container is parsed;
                    // the same 2 Hz arm keeps the panel honest without a listener.
                    subtitleTracks = controller.subtitleTracks()
                    pairing.tick()
                }
                // Bind uptime only needs second resolution; refresh it rarely so
                // the diagnostics line does not recompose at 10 Hz.
                if (tick % 20 == 0 && bindAtMs > 0L) {
                    bindUptimeSec = (android.os.SystemClock.elapsedRealtime() - bindAtMs) / 1000L
                }
                tick++
                delay(100L)
            }
        }
    }

    // The feed is rewritten ten times a second and the snapshot twice. The root reads only
    // the fields that change on an event; the clocks, the buffer and the diagnostics travel
    // as providers, read by the composables that draw them, so a film with its chrome down
    // recomposes nothing here between events.
    val frameState = playbackFlow.collectAsState()
    val filmPhase by remember { derivedStateOf { frameState.value.phase } }
    val filmPlaying by remember { derivedStateOf { frameState.value.playing } }
    val filmVolume by remember { derivedStateOf { frameState.value.volume } }
    val filmDurationMs by remember { derivedStateOf { frameState.value.durationMs } }
    val filmPositionMs = remember { { frameState.value.posMs } }
    val filmBufferedMs = remember { { frameState.value.bufferedMs } }
    val seekTargetMs = remember { { session.seekTargetMs } }
    val diagnosticsNow = remember { { snapshot } }
    val throughputNow = remember { { throughput } }
    val contentFrameRate by remember { derivedStateOf { snapshot.frameRate } }
    val filmHdr by remember { derivedStateOf { snapshot.hdrType } }
    val stage = session.stage
    val surfaceMode = playerSurfaceMode(stage)
    // Drawn over the film at full size, in its credits or ended; the video surface is never resized for it.
    val upNextShowing = upNextOffer != null && stage is MediaStage.Active
    // Offered at the credits while the film still runs: Left/Right stay seeks and OK is Play now,
    // so the card takes no key the film would have had, and offers no way to stop it by accident.
    val creditsCard = upNextShowing && filmPhase != PlaybackPhase.Ended
    // The chrome is hidden under the card; a side panel left open beside it would hold focus nobody can see used.
    LaunchedEffect(upNextShowing) {
        if (upNextShowing) openPanel = PlaybackPanel.None
    }

    // A film is on screen only once the house lights have lifted off it: until then
    // the clocks below would run behind the veil or inside the resync blank.
    val activeCastId = (stage as? MediaStage.Active)?.castId
    val pictureSettled = activeCastId != null && activeCastId == pictureSettledCastId
    val filmVisible = stage is MediaStage.Active &&
        surfaceMode == PlayerSurfaceMode.VisiblePlayback &&
        pictureSettled
    // The starting film is held paused at its first frame until here, so none of it plays
    // under the card; the player's own cap starts it if this never comes.
    val onPictureUp = remember {
        {
            controller.onPictureUp()
            pictureUpEpoch++
            Unit
        }
    }
    val onPictureSettled = remember {
        { pictureSettledCastId = (session.stage as? MediaStage.Active)?.castId }
    }
    LaunchedEffect(activeCastId) {
        if (activeCastId != null) {
            delay(REVEAL_SETTLE_FALLBACK_MS)
            if (pictureSettledCastId != activeCastId) {
                FlickLog.i("stage", "reveal settle fallback")
                pictureSettledCastId = activeCastId
            }
        }
    }

    // The library hub learns of casts from the stage, which leaves the control server's
    // `loadMedia` path untouched: a new castId reaches Checking exactly when this TV has
    // accepted a `loadMedia` for it.
    val stageCastId = when (stage) {
        is MediaStage.Checking -> stage.castId
        is MediaStage.Preparing -> stage.castId
        is MediaStage.Active -> stage.castId
        else -> null
    }
    LaunchedEffect(stageCastId) {
        if (stageCastId != null) library.onCastStarted(stageCastId) else library.onCastStopped(session.lastStoppedCastId)
    }
    val endedCastId = activeCastId?.takeIf { filmPhase == PlaybackPhase.Ended }
    LaunchedEffect(endedCastId) {
        if (endedCastId != null) library.onCastEnded(endedCastId) else library.onCastNotEnded()
    }
    LaunchedEffect(pairingSnapshot.devices) { library.onPhonesChanged() }

    // Let the session push TV→phone `error` frames through the live control
    // socket (preflight/backgrounded/fatal → phone S12 instead of a frozen UI).
    LaunchedEffect(server, session) { session.attachTerminal(server::sendTerminal); session.attachReady(server::sendReady); session.attachAudioSilent(server::sendAudioSilent); session.attachAudioTracks(server::sendAudioTracks) }

    // Return to baseline between casts: drop the detached PlayerView (+ its
    // SurfaceView) once the session leaves Active rather than holding it for hours.
    LaunchedEffect(surfaceMode) {
        if (surfaceMode == PlayerSurfaceMode.Hidden) playerView = null
    }

    // A new cast must never inherit the previous film's telemetry: stale bars or
    // a stale track list would be fabricated readings of the stream on screen.
    LaunchedEffect((stage as? MediaStage.Active)?.castId) {
        throughputHistory.clear()
        throughput = ThroughputSnapshot.EMPTY
        subtitleTracks = emptyList()
        openPanel = PlaybackPanel.None
        onlineSubtitles.onCastChanged((stage as? MediaStage.Active)?.castId)
        scrubFocused = false
        // The hint is once per CAST, and a re-target is a new film with a new
        // reading. The controller clears the reading itself; this clears the
        // record of having already given it.
        orientationHintShown = false
        // The notice is once per cast on exactly the same terms. It is cleared here
        // as well as by the player because the player's own latch is dropped by
        // every RELOAD too, and a subtitle attached mid-watch is the same film.
        silentAudioNoticeShown = false
        // Each event notice is once per cast too, and they are spent independently:
        // a film can lose its subtitle and refuse a turn, and both are worth saying.
        bandNoticesShown = emptySet()
    }

    // The library's decoded art is idle for the whole film; the decoder and the sample
    // buffer want that memory, and the disk cache gives the art back on the way out.
    LaunchedEffect(activeCastId) {
        if (activeCastId != null) trimLibraryArt()
    }

    // The silent-audio notice. Same split as the hint below: the reading is the
    // controller's, this is the whole of when it may be seen, and the screen owns
    // the words. It leads the band because it is the one of the two a viewer can
    // do nothing about — the tile the hint points at can still be found later.
    val silentAudioPhase = silentAudioNoticePhase(
        mimeType = controller.silentAudioMimeType,
        filmVisible = filmVisible,
        qualityShowing = showQuality,
        panelOpen = openPanel != PlaybackPanel.None,
        alreadyShown = silentAudioNoticeShown,
    )
    LaunchedEffect(silentAudioPhase) {
        when (silentAudioPhase) {
            SilentAudioNoticePhase.Waiting, SilentAudioNoticePhase.Spent -> Unit
            SilentAudioNoticePhase.Showing -> {
                delay(SILENT_AUDIO_NOTICE_MS)
                silentAudioNoticeShown = true
            }
        }
    }

    // Whether the notice still OCCUPIES the band, which outlasts its phase by the
    // length of its exit — and is therefore what the hint has to wait on, rather
    // than the phase itself.
    //
    // The phase turns over in one recomposition: the notice's `visible` goes false
    // and the hint's goes true in the same frame, so a 500 ms fade-out and a 200 ms
    // fade-in run concurrently at identical coordinates and two glass cards draw on
    // top of each other for most of a second. It is not a race — it is every film
    // that is both silent and sideways. Holding the claim for the exit is what
    // makes the queue a queue on screen and not only in the policy.
    //
    // The duration is [FlickMotion.BAND_HANDOVER_MS] and is never a literal here:
    // it is defined as the exit, so the two cannot drift apart. Under reduced
    // motion there is no exit to wait out — both transitions are instantaneous —
    // and half a second of empty band would be a dead beat rather than a handover.
    //
    // The claim is DERIVED and only its tail is latched, which is not a style
    // choice. An effect runs after the composition that triggered it, so a claim
    // raised entirely from one would be a frame late at the notice's ARRIVAL: the
    // hint would compute Showing against a stale false, start its fade-in, and be
    // reversed on the next pass — the same two-cards-at-once fault at the other
    // end of the notice's life. Reading the live phase here and latching only the
    // part that has to outlive it leaves no frame where the band is unclaimed.
    val silentAudioShowing = silentAudioPhase == SilentAudioNoticePhase.Showing
    val bandHandoverMs = if (shellReducedMotion) 0L else FlickMotion.BAND_HANDOVER_MS.toLong()
    var silentAudioBandClaim by remember { mutableStateOf(false) }
    LaunchedEffect(silentAudioShowing, bandHandoverMs) {
        if (silentAudioShowing) {
            silentAudioBandClaim = true
        } else if (silentAudioBandClaim) {
            delay(bandHandoverMs)
            silentAudioBandClaim = false
        }
    }
    val silentAudioHoldsBand = silentAudioShowing || silentAudioBandClaim

    // The band's event slot — see [BandNotice]. It sits between the silent-audio
    // reading and the orientation hint on the queue's own rule: it reports things a
    // viewer can do nothing about, so it goes ahead of the one card that points at a
    // control, and behind the one card nothing anywhere can undo.
    val bandNotice = pendingBandNotice(
        audioRestarting = controller.audioRestarted,
        subtitleDropped = controller.subtitleDropped,
        turnUnavailable = controller.turnNote == TurnNote.NotOnThisTv,
        alreadyShown = bandNoticesShown,
    )
    val bandSlotPhase = bandNoticePhase(
        notice = bandNotice,
        filmVisible = filmVisible,
        qualityShowing = showQuality,
        bandClaimed = silentAudioHoldsBand,
        panelOpen = openPanel != PlaybackPanel.None,
    )
    LaunchedEffect(bandSlotPhase, bandNotice) {
        val shown = bandNotice ?: return@LaunchedEffect
        when (bandSlotPhase) {
            BandNoticePhase.Waiting -> Unit
            BandNoticePhase.Spent -> bandNoticesShown = bandNoticesShown + shown
            BandNoticePhase.Showing -> {
                delay(BAND_NOTICE_MS)
                bandNoticesShown = bandNoticesShown + shown
            }
        }
    }

    // The same claim the silent-audio card holds, for the same reason and for exactly
    // the same span; the hint waits on both.
    val bandNoticeShowing = bandSlotPhase == BandNoticePhase.Showing
    var bandNoticeClaim by remember { mutableStateOf(false) }
    LaunchedEffect(bandNoticeShowing, bandHandoverMs) {
        if (bandNoticeShowing) {
            bandNoticeClaim = true
        } else if (bandNoticeClaim) {
            delay(bandHandoverMs)
            bandNoticeClaim = false
        }
    }
    val bandNoticeHoldsBand = bandNoticeShowing || bandNoticeClaim

    // The picture-orientation hint. The reading is the controller's — it is the
    // only thing that knows what the decoder was configured with — and the phase
    // below is the whole of when it may be seen; the screen renders it and
    // decides nothing.
    val hintPhase = orientationHintPhase(
        hint = controller.orientationHint,
        // Not merely Active: the reading lands while the cast is still starting,
        // and the clock may not run behind the connecting screen.
        filmVisible = filmVisible,
        qualityShowing = showQuality,
        // The band's occupancy, not any card's phase: a card that is still fading
        // out is still on the glass, and this is the only surface where all three
        // cards land on exactly the same coordinates.
        bandClaimed = silentAudioHoldsBand || bandNoticeHoldsBand,
        panelOpen = openPanel != PlaybackPanel.None,
        alreadyShown = orientationHintShown,
    )
    LaunchedEffect(hintPhase) {
        when (hintPhase) {
            OrientationHintPhase.Waiting -> Unit
            OrientationHintPhase.Spent -> orientationHintShown = true
            OrientationHintPhase.Showing -> {
                delay(ORIENTATION_HINT_MS)
                orientationHintShown = true
            }
        }
    }

    // The size choice multiplies the viewport-relative caption size the receiver
    // already computes; the platform caption-manager scale still governs the base.
    LaunchedEffect(subtitleSize) { subtitleSizePreference.update(subtitleSize.scale) }

    // With chrome hidden there is no focusable transport, so park focus on the
    // root catcher. Activity-level remote routing handles playback commands;
    // keeping a Compose focus owner also preserves ordinary fallback dispatch.
    LaunchedEffect(stage, chromeVisible, upNextShowing) {
        if (rootFocusCatcherEnabled(stage, chromeVisible) && !upNextShowing) {
            runCatching { rootFocus.requestFocus() }
        }
    }

    // A rename asked of a standby screen does not survive a cast arriving over it:
    // the dialog is dropped from composition above, and the request goes with it
    // rather than lying in wait to reopen a code when the film ends.
    LaunchedEffect(stage) {
        if (stage !is MediaStage.None) {
            renameTarget = null
            reopenPairingAfterRename = false
        }
    }

    // Quality flourish (T8): show briefly once a fresh session's picture is up.
    LaunchedEffect(stage, pictureSettled) {
        if (stage is MediaStage.Active) {
            if (!pictureSettled) return@LaunchedEffect
            showQuality = true
            delay(4500L)
            showQuality = false
        } else {
            showQuality = false
            capturedRemoteButton = null
            remoteSeekDeltaMs = null
            remoteSeekHeld = false
            remoteSeekGestureActive = false
            remoteSeekVisible = false
            scrubFocused = false
        }
    }

    // Hold the final seek delta briefly after key-up, then settle back to the
    // normal playback canvas. A new gesture cancels the pending dismissal.
    LaunchedEffect(remoteSeekGestureActive, remoteSeekDeltaMs) {
        if (!remoteSeekGestureActive && remoteSeekDeltaMs != null) {
            delay(700L)
            remoteSeekVisible = false
            delay(FlickMotion.SEEK_DELTA_CLEAR_MS)
            if (remoteSeekGestureActive) return@LaunchedEffect
            remoteSeekDeltaMs = null
            remoteSeekHeld = false
            remoteSeekSpeedLevel = 1
        }
    }

    // Hiding the chrome disposes the scrub bar, and its focus-loss callback races
    // the disposal. A stale `true` here would leave horizontal keys seeking over a
    // bar that is no longer on screen.
    //
    // The burst carries the mirrored invariant. It is the feedback for a BLIND
    // seek, but a crossing up/down pressed during a hold still pokes the chrome —
    // deliberately, so the remote never looks dead mid-gesture — and the chrome can
    // therefore arrive on top of a burst that began over bare film. Once the scrub
    // bar is drawing the target, the ghost and both timecodes, the burst is a
    // second account of one gesture.
    LaunchedEffect(chromeVisible) {
        if (chromeVisible) remoteSeekVisible = false else scrubFocused = false
    }

    // What reveals the chrome: a remote poke, or the film's own state changing
    // under the viewer (a phone-side pause, the end of the film, a rebuffer).
    //
    // Split out from the countdown below, and deliberately NOT keyed on
    // `session.seeking`. A blind left/right over bare film does not summon the
    // chrome — see the key handler — and while the two lived in one effect the
    // seek flag flipping true summoned it anyway, one frame later, on the app's
    // behalf.
    //
    // The poke is collected rather than keyed on: every remote key bumps it, and a key
    // read here would recompose this whole screen once per press. The flow's first
    // value stands in for the launch a key change used to cause.
    LaunchedEffect(session, filmPhase) {
        snapshotFlow { session.chromePoke }.collect { chromeVisible = true }
    }

    // Auto-hide (chromeFade), re-armed on every poke and state change.
    //
    // Paused counts now. A viewer who pauses and walks away used to be left with
    // the full transport panel across the bottom of a frozen frame for as long as
    // the pause lasted; the resting play key `PlaybackScreen` leaves behind is the
    // whole signal that state needs.
    //
    // An open side panel still suspends the countdown — the metrics histogram
    // spans 40 s and a track list has to be scannable — and now it must: the panel
    // has replaced the transport, so a countdown firing underneath it would take
    // away the bar the viewer expects to come back to.
    //
    // Re-armed once more when the picture comes up and again when it settles, so a
    // countdown begun in the tunnel or the resync blank does not take the chrome away
    // as the film lands.
    LaunchedEffect(session, filmPhase, session.seeking, openPanel, chromeVisible, pictureUpEpoch, pictureSettled) {
        if (!chromeVisible) return@LaunchedEffect
        val resting = filmPhase == PlaybackPhase.Playing || filmPhase == PlaybackPhase.Paused
        if (!resting || session.seeking || openPanel != PlaybackPanel.None) return@LaunchedEffect
        // Each poke restarts the countdown, as the poke key used to.
        snapshotFlow { session.chromePoke }.collectLatest {
            delay(4000L)
            chromeVisible = false
        }
    }

    // Refresh-rate matching, best-effort and derived from the CURRENT stage rather
    // than latched on the first frame rate ever seen — see
    // [preferredWindowRefreshRate]. The rate is deliberately held for the whole of
    // visible playback, chrome and open panels included: a mode switch on the
    // verified hardware costs a visible HDMI resync, and two of them per chrome
    // reveal is worse than chrome animating at the film's own cadence.
    val requestedRefreshRate = preferredWindowRefreshRate(
        presentingVideo = surfaceMode == PlayerSurfaceMode.VisiblePlayback,
        contentFrameRate = contentFrameRate,
    )
    // Same argument applied to the gap BETWEEN two films: a cast arriving over a
    // running one passes through the handshake, and a release committed there is
    // undone a second later at the same cadence — see [refreshRateHintDelayMs].
    // The effect is re-keyed on the delay so the settle is abandoned, not merely
    // outlived, the moment the next stage decides what the hint should be.
    // Recomputed only when the stage enters or leaves None, so it holds for the
    // whole None stretch and the settle it starts carries on into the handshake.
    val filmJustStopped = remember(stage is MediaStage.None) {
        stage is MediaStage.None && presentingMemory.wasPresenting
    }
    SideEffect { presentingMemory.wasPresenting = surfaceMode == PlayerSurfaceMode.VisiblePlayback }
    val refreshRateDelayMs = refreshRateHintDelayMs(
        requestedRate = requestedRefreshRate,
        castHandshakeInFlight = surfaceMode == PlayerSurfaceMode.CoveredConnecting,
        filmJustStopped = filmJustStopped,
    )
    LaunchedEffect(window, requestedRefreshRate, refreshRateDelayMs, playerView) {
        FlickLog.i("display", "pin hz=$requestedRefreshRate delayMs=$refreshRateDelayMs")
        if (refreshRateDelayMs > 0L) delay(refreshRateDelayMs)
        RefreshRateHelper.applyToWindow(window, requestedRefreshRate)
        // Only a `SurfaceView` has a surface of its own for the display to match a
        // cadence against. A turned film is presented through a `TextureView`,
        // whose frames are composited into the app's window instead of into a
        // layer of their own, so the surface-level hint has nothing to address and
        // the window hint above is the whole of what the panel is told. The
        // `SurfaceTexture` behind the TextureView is deliberately NOT wrapped in a
        // `Surface` to hint at: that would be a different Surface object from the
        // one ExoPlayer renders through, and hinting at it would claim a cadence
        // for a producer nobody is presenting.
        val surface = (playerView?.videoSurfaceView as? SurfaceView)?.holder?.surface
        RefreshRateHelper.applyToSurface(surface, requestedRefreshRate)
    }
    // A torn-down player must not leave the window pinned: nothing else runs after
    // this composable leaves, so the release has to be its own disposal.
    DisposableEffect(window) {
        onDispose { RefreshRateHelper.releaseWindow(window) }
    }

    val keepScreenOn = keepScreenOnWhilePresenting(
        presentingVideo = surfaceMode == PlayerSurfaceMode.VisiblePlayback,
        castHandshakeInFlight = surfaceMode == PlayerSurfaceMode.CoveredConnecting,
        pairingRendered = renameTarget == null && pairingSurfaceRendered(
            stage = stage,
            showSettings = showSettings,
            surface = pairingSnapshot.surface,
            pairedCount = pairingSnapshot.pairedCount,
        ),
        // Ship gate G2: `false` here restores the always-on screen.
        idleMayRest = summonIdleMayRest,
    )
    LaunchedEffect(window, keepScreenOn) { ScreenWakeHelper.applyToWindow(window, keepScreenOn) }
    DisposableEffect(window) {
        onDispose { ScreenWakeHelper.release(window) }
    }

    val revealRate = remember {
        { freshRevealRate((session.stage as? MediaStage.Active)?.castId, rateSample) }
    }
    // Read from state, not from [requestedRefreshRate], so it cannot lag a composition.
    val pinnedRate = remember {
        {
            preferredWindowRefreshRate(
                presentingVideo = playerSurfaceMode(session.stage) == PlayerSurfaceMode.VisiblePlayback,
                contentFrameRate = snapshot.frameRate,
            )
        }
    }

    val deviceLabel = pairingSnapshot.mostRecentDeviceLabel

    // Every %1$s on the connecting, playback, buffering and error surfaces is about the
    // phone driving THIS session, and the label above answers a different question —
    // which phone was PAIRED last. With two phones paired it names the wrong one, and
    // those surfaces put that name inside sentences that accuse. The control lease knows
    // which paired record authenticated the socket; the stored label is the fallback for
    // a TV nothing has connected to since it started.
    //
    // It outranks the freshly published snapshot for as long as a lease is held, so it
    // is what a rename has to reach: the key id it carries is the only thing that can
    // say a rename is about this phone — see [ControlServer.onPhoneRenamed].
    val controlPeer by server.controlPeer.collectAsState()
    val castDeviceLabel = controlPeer?.label ?: deviceLabel
    val leaseKeyId = controlPeer?.keyId
    LaunchedEffect(leaseKeyId) { library.onControlPeer(leaseKeyId) }
    // Looked up by the key id the lost lease carried, not through [controlPeer]: another
    // phone may connect while this film is held, and the notice is about the one it waits on.
    val reconnectingTo = if (session.reconnecting) {
        session.reconnectingKeyId?.let { keyId -> pairingSnapshot.devices.firstOrNull { it.keyId == keyId }?.label }
            ?: stringResource(R.string.device_fallback)
    } else {
        null
    }

    // The code the surface is actually offering, and the QR built from it.
    //
    // v4 puts the code IN the payload, so a rotation invalidates the symbol and it
    // must be re-encoded — but re-encoding is a ZXing pass plus a full-card bitmap
    // raster, and this composable recomposes with the 10 Hz position feed. Keying
    // the payload on the code makes that cost exactly one raster per rotation
    // (`CODE_TTL_MS`, 5 min) instead of ten a second: `QrCode` itself remembers on
    // the payload string, so an unchanged code re-uses the bitmap it already has.
    val pairCode = (pairingSnapshot.surface as? PairingSurface.Open)?.code ?: PairCodePlaceholder
    val qrPayload = remember(pairing, boundHost, boundPort, pairCode) {
        pairing.qrPayload(boundHost ?: "", boundPort, pairCode)
    }

    // Every way out of Settings, so the pairing code the pair screen gave up on
    // the way in comes back on the way out.
    val leaveSettings = {
        showSettings = false
        // Skipped when something inside Settings has already opened a code of its
        // own: Forget all and forgetting the last phone both reopen the surface
        // through the manager, and `requestOpen` would rotate that freshly issued
        // code away before anyone could finish reading it. Read from the manager
        // rather than from `pairingSnapshot`, which is a frame behind this press.
        if (reopenPairingOnExit && pairing.snapshot.value.surface is PairingSurface.Standby) {
            pairing.requestOpen()
        }
        reopenPairingOnExit = false
    }

    val handleRemoteKey by rememberUpdatedState<(AndroidKeyEvent) -> Boolean> { event ->
        if (event.action == AndroidKeyEvent.ACTION_DOWN) {
            houseKeys.tryEmit(Unit)
            val idleShowing = stage is MediaStage.None &&
                standbySurfaceFor(showSettings, pairingSnapshot.surface, pairingSnapshot.pairedCount) == StandbySurface.Idle
            library.onRemoteKey(libraryShowing = idleShowing && libraryState.value.link != LibraryLink.NONE)
            if (idleShowing && libraryState.value.link != LibraryLink.CONNECTED) doorbell.onIdleKey()
        }
        val button = event.toTvRemoteButton()
        val eventType = when (event.action) {
            AndroidKeyEvent.ACTION_DOWN -> TvRemoteEventType.Down
            AndroidKeyEvent.ACTION_UP -> TvRemoteEventType.Up
            else -> TvRemoteEventType.Other
        }
        val active = stage is MediaStage.Active
        val playbackGestures = receiverPlaybackGesturesEnabled(
            playbackActive = active,
            // The Up next card over an ended film owns the D-pad the way a side panel does.
            panelOpen = openPanel != PlaybackPanel.None || (upNextShowing && !creditsCard),
        )
        // The chrome is not drawn under the card, whatever its own state says.
        val chromeUp = chromeVisible && !upNextShowing
        val capturedBefore = capturedRemoteButton
        val seekButton = button == TvRemoteButton.Left || button == TvRemoteButton.Right
        val decision = tvRemoteDecision(
            button = button,
            eventType = eventType,
            repeatCount = event.repeatCount,
            playbackActive = playbackGestures,
            chromeVisible = chromeUp,
            scrubFocused = scrubFocused && !upNextShowing,
            capturedButton = capturedRemoteButton,
        )
        if (playbackGestures && eventType == TvRemoteEventType.Down && seekButton &&
            (decision.capture || capturedBefore == button)
        ) {
            if (decision.capture) {
                remoteSeekDeltaMs = 0L
                remoteSeekSpeedLevel = 1
                remoteSeekHeld = event.repeatCount > 0
                remoteSeekGestureActive = true
                // The burst is the feedback for a BLIND seek. With the chrome up
                // the scrub bar is already drawing the target, the ghost and both
                // timecodes, and a 38 %-wide wash over the panel would be a second
                // account of one gesture — and a full-height layer over the film
                // to give it.
                remoteSeekVisible = !chromeUp
            } else if (event.repeatCount > 0) {
                remoteSeekHeld = true
            }
        }
        if (decision.capture) capturedRemoteButton = button
        if (decision.releaseCapture) capturedRemoteButton = null
        // The burst belongs to whichever gesture holds the remote, so it is derived
        // from the capture rather than credited to the key that released one. Read
        // the other way round — "this release ended a horizontal hold" — any path
        // that ends a seek on a different button leaves the burst frozen over the
        // film with nothing behind it, and only the next seek clears it.
        if (decision.capture || decision.releaseCapture) {
            remoteSeekGestureActive = capturedRemoteButton == TvRemoteButton.Left ||
                capturedRemoteButton == TvRemoteButton.Right
        }
        // A seek over bare film deliberately does NOT summon the chrome. Quick-seek
        // without bringing up UI is the convention on every TV player, and it is
        // also what keeps the gesture self-consistent: revealing the chrome here
        // would make the second tap of a double-tap a focus move rather than
        // another ten seconds. Center/up/down still reveal, so nothing is
        // unreachable.
        val blindSeek = seekButton && !chromeUp && playbackGestures
        if (eventType == TvRemoteEventType.Down && active && button != TvRemoteButton.Other && !blindSeek && !creditsCard) {
            session.pokeChrome()
        }
        when (val command = decision.command) {
            TvRemoteCommand.RevealChrome -> Unit // pokeChrome above is the reveal signal.
            TvRemoteCommand.TogglePlayPause -> when {
                creditsCard -> library.playUpNext()
                frameState.value.playing -> session.onPause()
                else -> session.onPlay()
            }
            is TvRemoteCommand.SeekBy -> {
                remoteSeekDeltaMs = (remoteSeekDeltaMs ?: 0L) + command.deltaMs
                remoteSeekSpeedLevel = command.speedLevel
                session.onSkip(command.deltaMs)
            }
            null -> Unit
        }
        decision.consume
    }

    DisposableEffect(remoteKeys) {
        val bridge: (AndroidKeyEvent) -> Boolean = { handleRemoteKey(it) }
        remoteKeys.attach(bridge)
        onDispose { remoteKeys.detach(bridge) }
    }

    // TV Back convention: dismiss the top surface rather than kill the app + the
    // whole cast (finish() would release the player and tear down the servers).
    val standbyBackConsumed = showSettings || pairingSnapshot.surface is PairingSurface.Open ||
        pairingSnapshot.surface is PairingSurface.Locked || pairingSnapshot.surface is PairingSurface.Confirming ||
        stage is MediaStage.Checking || stage is MediaStage.Preparing || stage is MediaStage.Active || stage is MediaStage.Error
    BackHandler(enabled = standbyBackConsumed) {
        when {
            showSettings -> leaveSettings()
            // Back over a prompt is a refusal, not a dismissal: it is above the
            // ordinary surface close so that dismissing the question can never be the
            // thing that leaves it unanswered and running down its clock. Denying is
            // also what Back means everywhere else on this TV — undo the top surface —
            // and it is the safe direction for a gate whose whole job is to withhold.
            pairingSnapshot.surface is PairingSurface.Confirming -> pairing.denyPendingPair()
            pairingSnapshot.surface is PairingSurface.Open || pairingSnapshot.surface is PairingSurface.Locked -> pairing.closeSurface()
            stage is MediaStage.Checking || stage is MediaStage.Preparing -> if (!server.stopLocalCast()) session.backToStandby()
            // The card is the topmost surface; Back takes it away, leaving the credits
            // playing or the ended film's own Watch again chrome.
            stage is MediaStage.Active && upNextShowing -> library.dismissUpNext()
            // An open side panel is the topmost surface: dismiss it before Back is
            // allowed to hide the chrome underneath it or end the cast.
            stage is MediaStage.Active && openPanel == PlaybackPanel.FindSubtitles -> openPanel = PlaybackPanel.Subtitles
            stage is MediaStage.Active && openPanel != PlaybackPanel.None -> openPanel = PlaybackPanel.None
            stage is MediaStage.Active && chromeVisible -> chromeVisible = false
            stage is MediaStage.Active -> if (!server.stopLocalCast()) session.backToStandby()
            stage is MediaStage.Error -> session.backToStandby()
        }
    }
    // Back at the root of an armed TV keeps the Activity alive. From 12 the platform
    // only moves a root task back when the home app launched it; a voice, store or
    // `am start` launch would finish() it, taking the server and the arming with it.
    BackHandler(enabled = summonArmed && !standbyBackConsumed) { activity?.moveTaskToBack(true) }

    FlickTvTheme {
        // Keep diagnostics inside the same viewport-relative overscan contract as
        // the redesigned screen chrome at both 1080p and 4K.
        val safeArea = rememberTvSafeAreaPadding()
        val reducedMotion = LocalReducedMotion.current
        val windowEntrance = LocalWindowEntrance.current
        Box(
            modifier = Modifier
                .fillMaxSize()
                // The room is lit; a cast brings the house dark. Under the standby and
                // fault faces this is what a cross-fade passes through, and under a
                // summoned handshake what the tunnel rises out of.
                .background(if (stage is MediaStage.None || stage is MediaStage.Error) FlickRoom.Canvas else FlickColor.Canvas)
                .focusRequester(rootFocus)
                .focusable(enabled = rootFocusCatcherEnabled(stage, chromeVisible) && !upNextShowing),
        ) {
            // The film, hosted once for the whole cast. Its view must never change parent:
            // moving it detaches it from the window, which destroys its surface and hands
            // the decoder a new one (a dropped picture, and a Dolby Vision pipeline re-bound)
            // just as the film arrives.
            StageFilmLayers(
                stage = stage,
                // The playback screen composes once the show has handed the screen over: the
                // tunnel animates on the main thread, so the Active seam's frame stays small.
                playbackReady = !filmStaging.staged,
                surface = {
                    PlayerSurface(
                        controller = controller,
                        subtitleSizePreference = subtitleSizePreference,
                        onViewAvailable = { playerView = it },
                        modifier = Modifier.fillMaxSize(),
                    )
                },
            ) {
                PlaybackScreen(
                    playing = filmPlaying,
                    phase = filmPhase,
                    positionMs = filmPositionMs,
                    durationMs = filmDurationMs,
                    bufferedMs = filmBufferedMs,
                    targetMs = seekTargetMs,
                    seeking = session.seeking,
                    volume = filmVolume,
                    title = session.title,
                    deviceLabel = castDeviceLabel,
                    hdr = filmHdr,
                    // The house lights are still staging the film: it plays in the
                    // tunnel's window, and nothing of this screen but the film may
                    // draw over the tunnel around it.
                    chromeVisible = chromeVisible && pictureSettled && !filmStaging.staged && !upNextShowing,
                    staged = filmStaging.staged,
                    quality = if (showQuality) qualityInfo(snapshot) else null,
                    remoteSeekDeltaMs = remoteSeekDeltaMs,
                    remoteSeekSpeedLevel = remoteSeekSpeedLevel,
                    remoteSeekHeld = remoteSeekHeld,
                    remoteSeekVisible = remoteSeekVisible,
                    onBack10 = { session.onSkip(-10_000L) },
                    onPlayPause = { if (frameState.value.playing) session.onPause() else session.onPlay() },
                    onForward10 = { session.onSkip(10_000L) },
                    // Passing this is what lets the Ended state offer "Watch again" at
                    // all: without it the screen deliberately leaves the primary key
                    // inert rather than relabelling a control that would resume nothing.
                    onReplay = { session.onSeek(0L); session.onPlay() },
                    onSetVolume = { session.onSetVolume(it) },
                    playFocusRequester = playFocus,
                    diagnostics = diagnosticsNow,
                    throughput = throughputNow,
                    subtitleTracks = subtitleTracks,
                    subtitleSize = subtitleSize,
                    // Compose state the player writes from `onTracksChanged`; the pick goes
                    // through the session so it becomes the cast's choice and reaches the phone.
                    audioTracks = controller.audioTracks,
                    // Owned by the controller rather than mirrored here: it
                    // is the thing that knows what the decoder was given, and
                    // it resets the choice with every new film.
                    videoRotation = controller.videoRotation,
                    autoVideoRotationDegrees = controller.autoVideoRotationDegrees,
                    turnNote = controller.turnNote,
                    orientationHint = controller.orientationHint
                        .takeIf { hintPhase == OrientationHintPhase.Showing },
                    silentAudioMimeType = controller.silentAudioMimeType
                        .takeIf { silentAudioPhase == SilentAudioNoticePhase.Showing },
                    bandNotice = bandNotice.takeIf { bandNoticeShowing },
                    reconnectingTo = reconnectingTo,
                    openPanel = openPanel,
                    onOpenPanel = {
                        // Ahead of the panel's first composition, so a cached list is
                        // already there for focus to land on.
                        if (it == PlaybackPanel.FindSubtitles) onlineSubtitles.open()
                        openPanel = it
                    },
                    onScrubFocusChanged = { scrubFocused = it },
                    onSelectSubtitleTrack = { id ->
                        controller.selectSubtitleTrack(id)
                        // Media3 confirms the selection asynchronously; show the
                        // command immediately and let the 2 Hz re-read above
                        // reconcile it against what the player actually did.
                        subtitleTracks = subtitleTracks.map { it.copy(isSelected = id != null && it.id == id) }
                    },
                    onSelectSubtitleSize = { subtitleSizeOrdinal = it.ordinal },
                    findSubtitles = onlineSubtitleState.takeIf { activeCastId != null },
                    onChooseSubtitleLanguage = onlineSubtitles::chooseLanguage,
                    onPickOnlineSubtitle = onlineSubtitles::pick,
                    onRetryOnlineSubtitles = onlineSubtitles::retry,
                    onOnlineSubtitleAttached = onlineSubtitles::acknowledgeAttached,
                    onSelectAudioTrack = { session.onSelectAudioTrack(it) },
                    onSelectVideoRotation = { controller.setVideoRotation(it) },
                    // Same terminal path as Back on the playback surface.
                    onEndSession = { if (!server.stopLocalCast()) session.backToStandby() },
                    dimReading = filmDimReading,
                    // The film is hosted beneath this screen, not inside it.
                    drawsCanvas = false,
                )
                // The dev HUD may only paint over bare film. The chrome now owns
                // the top-left corner (source pill above the focusable END
                // SESSION pill) and its side panels claim the full height above
                // the transport, so with chrome up this plate would cover
                // focusables and hide their amber ring; while chrome is up the
                // Stream metrics panel is the read (spec §5.5).
                AnimatedVisibility(
                    visible = metricsEnabled && !chromeVisible && !filmStaging.staged,
                    enter = fadeIn(FlickMotion.orSnap(reducedMotion, FlickMotion.chromeFadeIn())),
                    // The pills slide in from above the frame and cover only the plate's top rows,
                    // so the HUD leaves into bare film like any other overlay (FILM_EXIT_MS). The
                    // brief overlap mirrors the hide, where this plate's fade-in already crosses the
                    // pills' exit.
                    exit = fadeOut(FlickMotion.orSnap(reducedMotion, FlickMotion.filmExit())),
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(safeArea),
                ) {
                    MetricsOverlay(snapshot = diagnosticsNow())
                }
                upNextOffer?.takeIf { upNextShowing }?.let { offer ->
                    UpNextCard(
                        offer = offer,
                        play = libraryState.value.play,
                        onPlayNow = { library.playUpNext() },
                        backToLibraryOffered = !creditsCard,
                        // The same exit as Back on the playback surface: the phone is told
                        // the cast stopped, and standby is the library.
                        onBackToLibrary = {
                            library.dismissUpNext()
                            if (!server.stopLocalCast()) session.backToStandby()
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }

            // The still faces: standby, and the fault card. They live outside
            // `when (stage)` so the face a cast arrives over is retained — frozen,
            // unfocusable and silent — under the closing house lights until they
            // report it dark, instead of being cut on the stage's first frame. A
            // retained pair face keeps drawing its frozen code and QR after
            // pairingSurfaceRendered has gone false: until onLightsDown (LIGHTS_DOWN_MS
            // on an uninterrupted close) and never longer than RETAINED_SHELL_LIMIT_MS.
            val liveFace = shellFaceFor(stage)
            // Shared with the foreground gate above, so what the app is willing to
            // open a code for and what it actually draws can never be two different
            // answers — see [standbySurfaceFor].
            val standbyState = if (stage is MediaStage.None) {
                StandbyState(
                    surface = standbySurfaceFor(
                        showSettings = showSettings,
                        surface = pairingSnapshot.surface,
                        pairedCount = pairingSnapshot.pairedCount,
                    ),
                    code = pairCode,
                    codeExpiresAtElapsedMs =
                        (pairingSnapshot.surface as? PairingSurface.Open)?.expiresAtElapsedMs,
                    qrPayload = qrPayload,
                    confirming = pairingSnapshot.surface as? PairingSurface.Confirming,
                )
            } else {
                null
            }
            // Read so that releasing the retained face recomposes the shell; the
            // memory itself is not observable.
            @Suppress("UNUSED_VARIABLE")
            val releaseTick = shellRelease
            // Observed so ON_START always recomposes the shell and clears [ShellMemory.offstage].
            val started = lifecycleStarted
            val offstage = shellMemory.offstage
            val epochNow = if (liveFace != null && shellMemory.lastLiveFace == null) {
                shellMemory.epoch + 1
            } else {
                shellMemory.epoch
            }
            val retainedNow: ShellSlot? = when {
                liveFace != null -> null
                offstage -> null
                shellMemory.retained != null -> shellMemory.retained
                else -> shellMemory.lastLiveFace?.let {
                    ShellSlot(it, shellMemory.lastStandby, shellMemory.epoch, interactive = false)
                }
            }
            val slot = liveFace?.let { ShellSlot(it, standbyState, epochNow, interactive = true) } ?: retainedNow
            val slotIdentity = slot?.let { Triple(it.face.kind(), it.epoch, it.standby?.surface) }
            val shellKeyNow = if (offstage && slotIdentity != shellMemory.keyedIdentity) {
                shellMemory.shellKey + 1
            } else {
                shellMemory.shellKey
            }
            SideEffect {
                if (liveFace != null) {
                    shellMemory.lastLiveFace = liveFace
                    if (standbyState != null) shellMemory.lastStandby = standbyState
                    shellMemory.retained = null
                } else {
                    shellMemory.lastLiveFace = null
                    shellMemory.retained = retainedNow
                }
                shellMemory.epoch = epochNow
                shellMemory.shellKey = shellKeyNow
                shellMemory.keyedIdentity = slotIdentity
                if (offstage && started) shellMemory.offstage = false
                // After this frame's seam was planned, so one film's dim never seeds a later one.
                if (stage !is MediaStage.Active) filmDimReading.drawn = 0f
            }
            val onLightsDown = remember {
                {
                    shellMemory.retained = null
                    shellRelease++
                    Unit
                }
            }
            // A curtain interrupted before it reports dark must not leave a frozen face
            // composed for the rest of the cast.
            LaunchedEffect(retainedNow != null) {
                if (retainedNow != null) {
                    delay(RETAINED_SHELL_LIMIT_MS)
                    onLightsDown()
                }
            }
            if (slot != null) key(shellKeyNow) {
                val shellSwap = if (reducedMotion) {
                    FlickMotion.cut()
                } else {
                    ContentTransform(
                        targetContentEnter = fadeIn(FlickMotion.stateEffects()),
                        initialContentExit = fadeOut(FlickMotion.fastStateEffects()),
                        sizeTransform = null,
                    )
                }
                AnimatedContent(
                    targetState = slot,
                    contentKey = { it.face.kind() to it.epoch },
                    transitionSpec = { shellSwap },
                    label = "shell",
                ) { shown ->
                    val hostInteractive = shown.interactive &&
                        transition.targetState == EnterExitState.Visible
                    ShellGate(hostInteractive) {
                        CompositionLocalProvider(
                            LocalShellRetained provides !shown.interactive,
                            LocalHouseLit provides true,
                        ) {
                            when (val face = shown.face) {
                                ShellFace.Standby -> {
                                    // Only non-video standby surfaces animate. The outgoing subtree
                                    // is immediately removed from focus/semantics while it finishes
                                    // its exit, so D-pad input cannot reach stale controls.
                                    //
                                    // `contentKey` is the surface alone: a code rotation must update
                                    // the visible pair screen in place rather than cross-fade the
                                    // screen with itself.
                                    val standbyMotion = rememberStandbyMotion()
                                    // One bed under both surfaces: each paints its own opaque
                                    // bed inside its fading layer, and with nothing beneath
                                    // them the crossfade dips toward bare Canvas mid-swap.
                                    AnimatedContent(
                                        targetState = shown.standby!!,
                                        modifier = Modifier.fillMaxSize().idleAmbientBackground(),
                                        contentKey = { it.surface },
                                        transitionSpec = {
                                            if (reducedMotion) {
                                                FlickMotion.cut()
                                            } else {
                                                standbyTransform(
                                                    from = initialState.surface,
                                                    to = targetState.surface,
                                                    motion = standbyMotion,
                                                )
                                            }
                                        },
                                        label = "standbySurface",
                                    ) { rendered ->
                                        val renderedSurface = rendered.surface
                                        val interactive = standbySurfaceInteractive(
                                            renderedSurface,
                                            standbyState?.surface,
                                            hostInteractive,
                                        )
                                        ShellGate(interactive) {
                                            when (renderedSurface) {
                                                StandbySurface.Settings -> SettingsScreen(
                                                    tvName = tvName,
                                                    pairedSummary = if (pairingSnapshot.pairedCount == 0) stringResource(R.string.settings_paired_none)
                                                        else stringResource(R.string.settings_paired_count, pairingSnapshot.pairedCount),
                                                    pairedPhones = pairingSnapshot.devices,
                                                    // Through the server, not straight to the
                                                    // manager: forgetting the phone that is
                                                    // connected right now must also end its
                                                    // session, and only the server owns that.
                                                    //
                                                    // Reaching zero phones closes this screen for
                                                    // the same reason Forget all does. It is not
                                                    // only that there is no list left to show:
                                                    // `PairingManager.forget` takes the Forget-all
                                                    // path when the store empties, which opens a
                                                    // live pairing code, and Settings outranks Pair
                                                    // in the surface router above — so leaving it open
                                                    // would leave a code that is valid, rotating
                                                    // and accepting attempts while nothing on
                                                    // screen renders it. Closing hands the router
                                                    // to `pairedCount == 0 -> Pair`, which does.
                                                    // The count is read from the store rather than
                                                    // from `pairingSnapshot`, which is a frame
                                                    // behind this press.
                                                    onForgetPhone = { keyId ->
                                                        val forgotten = server.forget(keyId)
                                                        // After `server.forget` has returned, so
                                                        // neither the manager monitor nor the
                                                        // server's lock is held.
                                                        if (forgotten) {
                                                            libraryServer.forget(keyId)
                                                            updateServer?.forget(keyId)
                                                            logsServer.forget(keyId)
                                                        }
                                                        if (forgotten && pairing.pairedCount() == 0) leaveSettings()
                                                        forgotten
                                                    },
                                                    // Straight to the manager, NOT through the
                                                    // server: a rename changes the label and
                                                    // nothing else, so there is no session to
                                                    // revoke — and `ControlServer.forget` takes the
                                                    // manager monitor before `serverLock`, so
                                                    // routing a manager write back through the
                                                    // server is the lock order that deadlocks. The
                                                    // server is TOLD the new name once that write
                                                    // has returned, by a call that takes no lock;
                                                    // see the commit below.
                                                    //
                                                    onRenamePhone = { keyId ->
                                                        pairing.pairedDevices()
                                                            .firstOrNull { it.keyId == keyId }
                                                            ?.let {
                                                                reopenPairingAfterRename = false
                                                                renameTarget = RenameTarget.Phone(keyId, it.label)
                                                            }
                                                    },
                                                    metricsEnabled = metricsEnabled,
                                                    onRename = {
                                                        reopenPairingAfterRename = false
                                                        renameTarget = RenameTarget.Tv(tvName)
                                                    },
                                                    onToggleMetrics = { metricsEnabled = !metricsEnabled },
                                                    onForgetAll = {
                                                        if (server.forgetAllPairings()) {
                                                            libraryServer.forgetAll()
                                                            updateServer?.forgetAll()
                                                            logsServer.forgetAll()
                                                            leaveSettings()
                                                        }
                                                    },
                                                    autoplayNext = autoplayNext,
                                                    onToggleAutoplayNext = {
                                                        autoplayNext = !autoplayNext
                                                        libraryPrefs.autoplayNext = autoplayNext
                                                    },
                                                    updatesAllowed = updatesAllowed.takeIf { BuildConfig.IN_APP_UPDATES },
                                                    onOpenUpdateSettings = openInstallSettings,
                                                    onDone = leaveSettings,
                                                    diagnosticsVisible = showDiagnostics,
                                                    // Subscribed inside this lambda, not at the root
                                                    // of this composable — see [rememberDiagnosticsLines].
                                                    diagnostics = rememberDiagnosticsLines(showDiagnostics),
                                                    onToggleDiagnostics = { showDiagnostics = !showDiagnostics },
                                                    openForCasts = openRow,
                                                    onOpenForCasts = { activity?.let(summoner::onRowPressed) },
                                                    onClearDiagnostics = { FlickLog.clear() },
                                                )

                                                StandbySurface.Pair -> PairScreen(
                                                    tvName = tvName,
                                                    code = rendered.code,
                                                    qrPayload = rendered.qrPayload,
                                                    host = boundHost ?: "",
                                                    port = boundPort,
                                                    networkFace = pairNetworkFace(
                                                        hasSiteLocalIpv4 = lanHost != null,
                                                        hasAnyIpv4 = anyIpv4,
                                                        boundPort = boundPort,
                                                    ),
                                                    discoverable = nsd.advertising,
                                                    bindUptimeSec = bindUptimeSec,
                                                    rebindCount = rebindCount,
                                                    lastTeardown = lastTeardown,
                                                    codeExpiresAtElapsedMs = rendered.codeExpiresAtElapsedMs,
                                                    // Read from the live snapshot rather than the
                                                    // captured `rendered`, exactly as the Settings
                                                    // branch above reads its paired count: the seal
                                                    // has to show on the frame it lands.
                                                    pairingSealed = pairingSnapshot.surface is PairingSurface.Sealed,
                                                    // The physical-presence half of the ceiling.
                                                    // Nothing reachable over the LAN can call this;
                                                    // it takes a button press in the room.
                                                    // The Boolean was discarded, which left the one key
                                                    // a sealed surface offers inert forever while the
                                                    // seal promised pairing would reopen here. False is
                                                    // always the refused durable write: `!surfaceSealed`
                                                    // is unreachable from a key only a seal draws.
                                                    onResumePairing = { resumeFailed = !pairing.resumePairing() },
                                                    resumeFailed = resumeFailed,
                                                    saveFailedLabel = pairingSnapshot.saveFailedLabel,
                                                    lockedRetryAtElapsedMs =
                                                        (pairingSnapshot.surface as? PairingSurface.Locked)?.retryAtElapsedMs,
                                                    // Snapshotted, so the card finishes its exit
                                                    // still naming the phone it was asking about.
                                                    confirmDeviceLabel = rendered.confirming?.deviceLabel,
                                                    confirmExpiresAtElapsedMs = rendered.confirming?.expiresAtElapsedMs,
                                                    // Straight to the manager, NOT through the
                                                    // server: there is no lease to revoke or install
                                                    // here — the socket that asked is waiting on the
                                                    // decision itself — and `ControlServer.forget`
                                                    // takes the manager monitor before `serverLock`,
                                                    // so routing a manager write back through the
                                                    // server is the lock order that deadlocks.
                                                    //
                                                    // Nothing on the LAN can reach either of these.
                                                    // That is the whole point: the QR carries the
                                                    // live code, so being able to read the screen is
                                                    // enough to submit a correct one — and pressing a
                                                    // button on the television is not.
                                                    onAllowPair = { pairing.allowPendingPair() },
                                                    onDenyPair = { pairing.denyPendingPair() },
                                                    onRename = {
                                                        reopenPairingAfterRename = true
                                                        pairing.closeSurface()
                                                        renameTarget = RenameTarget.Tv(tvName)
                                                    },
                                                    // With nothing paired the router never reaches
                                                    // Idle, so this is the only route into Settings
                                                    // on a factory-fresh TV.
                                                    //
                                                    // The pairing surface comes down on the way in
                                                    // and goes back up on the way out. The latch is
                                                    // unconditional because every state that renders
                                                    // this screen is owed one back: an Open code, a
                                                    // Locked countdown that must resume showing
                                                    // itself, and the standby-with-no-phones case
                                                    // this screen exists to resolve. Which of them
                                                    // it is, is the manager's decision, not this
                                                    // lambda's — `requestOpen` republishes the
                                                    // lockout if one is still running, and refuses
                                                    // outright while the surface is sealed.
                                                    onOpenSettings = {
                                                        reopenPairingOnExit = true
                                                        pairing.closeSurface()
                                                        showSettings = true
                                                    },
                                                )

                                                StandbySurface.PairSuccess -> Box(
                                                    Modifier.fillMaxSize().background(FlickRoom.Canvas),
                                                    contentAlignment = Alignment.Center,
                                                ) {
                                                    Text(
                                                        text = stringResource(R.string.pair_success),
                                                        style = FlickType.display(sizeSp = 34),
                                                        color = FlickRoom.OnSurface,
                                                    )
                                                }

                                                // Read here, not at the root, so a catalog or
                                                // play-state change recomposes only this branch.
                                                StandbySurface.Idle -> if (libraryState.value.link != LibraryLink.NONE) {
                                                    LibraryScreen(
                                                        hub = library,
                                                        onPairAnother = { pairing.requestOpen() },
                                                        onOpenSettings = { showSettings = true },
                                                    )
                                                } else {
                                                    IdleScreen(
                                                        pairedLabel = deviceLabel,
                                                        onPairAnother = { pairing.requestOpen() },
                                                        onOpenSettings = { showSettings = true },
                                                        doorbell = doorbellFace,
                                                        doorbellReason = doorbellReason,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }

                                // The screen offers no retry: a failed v2 cast must get a fresh
                                // cast ID and media token, and only the sender can mint those.
                                is ShellFace.Fault -> ErrorScreen(
                                    face = face.face,
                                    deviceLabel = castDeviceLabel,
                                    onDismiss = { session.backToStandby() },
                                    beforeReady = face.beforeReady,
                                )
                            }
                        }
                    }
                }
            }

            HouseLights(
                stage = houseStageFor(stage),
                awaitOnScreen = { windowEntrance?.awaitShown() },
                // The last Active frame's dim: beginLoad has already cleared the seek
                // by the time the new cast's first stage composes.
                filmDimNow = { filmDimReading.drawn },
                offstage = offstage,
                freshRate = revealRate,
                pinnedRate = pinnedRate,
                deviceLabel = castDeviceLabel,
                title = session.title,
                cadence = cadence,
                keyPresses = houseKeys,
                onLightsDown = onLightsDown,
                onPictureUp = onPictureUp,
                onPictureSettled = onPictureSettled,
                filmStaging = filmStaging,
                awaitFilmFlowing = { awaitFramesFlowing(controller::renderedVideoFrames) },
                filmFrames = filmSnapshots,
            )

            // Gated on the stage, and composed outside the router only because it may
            // cover any standby surface. A cast arriving under it used to leave a
            // focus-trapping modal over the playing film holding the whole D-pad, so
            // the remote could not reach the transport at all.
            renameTarget?.takeIf { stage is MediaStage.None }?.let { target ->
                RenameLabelDialog(
                    title = stringResource(
                        when (target) {
                            is RenameTarget.Tv -> R.string.rename_tv_title
                            is RenameTarget.Phone -> R.string.rename_phone_title
                        },
                    ),
                    currentName = target.currentName,
                    onCommit = { next ->
                        when (target) {
                            is RenameTarget.Tv -> {
                                val saved = pairing.renameTv(next)
                                if (saved) {
                                    tvName = pairing.tvName
                                    if (boundPort > 0) {
                                        nsd.register(
                                            tvName,
                                            boundPort,
                                            Build.MODEL ?: "Android TV",
                                            NsdAdvertiser.STATE_READY,
                                            pairing.tvId,
                                        )
                                    }
                                }
                                saved
                            }

                            is RenameTarget.Phone -> pairing.pairedDevices()
                                .firstOrNull { it.keyId == target.keyId }
                                ?.let { current ->
                                    val renamed = current.label == next ||
                                        pairing.rename(target.keyId, next)
                                    // AFTER the manager write has returned, so the
                                    // manager monitor is no longer held: `ControlServer`
                                    // takes that monitor before `serverLock` on the
                                    // forget path, and this must not be the call that
                                    // takes the two the other way round. It acquires no
                                    // lock at all.
                                    //
                                    // `next` is what the store now holds: the dialog
                                    // normalizes before it commits and `rename`
                                    // normalizes again, and [normalizeLabel] is
                                    // idempotent.
                                    if (renamed) server.onPhoneRenamed(target.keyId, next)
                                    renamed
                                }
                                ?: false
                        }
                    },
                    onDismiss = {
                        renameTarget = null
                        // The stage is part of the guard, not only the surface. With a
                        // cast on screen the router draws no pair surface at all, so a
                        // code opened here would be live, rotating and accepting
                        // attempts with nothing rendering it — the one state
                        // `closeSurface` and `pairingSurfaceRendered` exist to make
                        // impossible.
                        if (reopenPairingAfterRename) {
                            reopenPairingAfterRename = false
                            if (session.stage is MediaStage.None &&
                                pairing.snapshot.value.surface is PairingSurface.Standby
                            ) {
                                pairing.requestOpen()
                            }
                        }
                    },
                )
            }

            // Over the standby surfaces only: an update is refused while a film is up (§5 busy).
            if (stage is MediaStage.None) {
                UpdateOverlay(
                    ui = updateUi,
                    onOpenInstallSettings = openInstallSettings,
                    onDismiss = { updateServer?.dismissNotice() },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }

    LaunchedEffect(pairingSnapshot.surface) {
        if (pairingSnapshot.surface !is PairingSurface.Sealed) resumeFailed = false
        if (pairingSnapshot.surface is PairingSurface.Success) { delay(1_500); pairing.finishSuccess() }
    }
}

/**
 * The specs a standby transition needs, resolved once in composition.
 *
 * `AnimatedContent`'s `transitionSpec` is NOT a composable lambda, so the scheme
 * accessors cannot be called inside it; they are read here and captured.
 */
private class StandbyMotion(
    val travelIn: FiniteAnimationSpec<IntOffset>,
    val travelOut: FiniteAnimationSpec<IntOffset>,
    val punchIn: FiniteAnimationSpec<Float>,
    val punchOut: FiniteAnimationSpec<Float>,
    val fadeIn: FiniteAnimationSpec<Float>,
    val fadeOut: FiniteAnimationSpec<Float>,
)

@Composable
private fun rememberStandbyMotion(): StandbyMotion = StandbyMotion(
    travelIn = FlickMotion.panelSpatial(),
    travelOut = FlickMotion.flickSettleSpatial(),
    punchIn = FlickMotion.panelSpatial(),
    punchOut = FlickMotion.flickSettleSpatial(),
    fadeIn = FlickMotion.stateEffects(),
    fadeOut = FlickMotion.fastStateEffects(),
)

/**
 * Standby transitions with a direction a viewer can read from the sofa.
 *
 * Settings is a drill-in and comes from the right; Pair and Idle are two states of
 * one standby and exchange vertically; the pairing confirmation punches in, because
 * it reports an event rather than presenting a place. Geometry takes the spatial
 * springs; alpha takes the effects springs, and the exit leads so two surfaces are
 * never legible over each other.
 */
private fun standbyTransform(
    from: StandbySurface,
    to: StandbySurface,
    motion: StandbyMotion,
): ContentTransform = when {
    to == StandbySurface.Settings || from == StandbySurface.Settings -> {
        val sign = if (to == StandbySurface.Settings) 1 else -1
        (
            fadeIn(motion.fadeIn) + slideInHorizontally(
                animationSpec = motion.travelIn,
                initialOffsetX = { sign * it / STANDBY_TRAVEL_DIVISOR },
            )
            ).togetherWith(
            fadeOut(motion.fadeOut) + slideOutHorizontally(
                animationSpec = motion.travelOut,
                targetOffsetX = { -sign * it / STANDBY_TRAVEL_DIVISOR },
            ),
        )
    }

    to == StandbySurface.PairSuccess || from == StandbySurface.PairSuccess -> {
        (
            fadeIn(motion.fadeIn) + scaleIn(
                initialScale = STANDBY_PUNCH_IN_SCALE,
                animationSpec = motion.punchIn,
            )
            ).togetherWith(
            fadeOut(motion.fadeOut) + scaleOut(
                targetScale = STANDBY_PUNCH_OUT_SCALE,
                animationSpec = motion.punchOut,
            ),
        )
    }

    else -> {
        val sign = if (to == StandbySurface.Idle) 1 else -1
        (
            fadeIn(motion.fadeIn) + slideInVertically(
                animationSpec = motion.travelIn,
                initialOffsetY = { sign * it / STANDBY_TRAVEL_DIVISOR },
            )
            ).togetherWith(
            fadeOut(motion.fadeOut) + slideOutVertically(
                animationSpec = motion.travelOut,
                targetOffsetY = { -sign * it / STANDBY_TRAVEL_DIVISOR },
            ),
        )
    }
}

/**
 * The film's layers: the player surface, hosted at one place from the first handshake
 * stage to the end of the cast, and the playback screen over it once the film is Active.
 * The surface's group is the same across Checking → Preparing → Active, so its view is
 * never detached; nothing here may ever move it. [playbackReady] holds the playback screen
 * back while the house lights still stage the film.
 */
@Composable
internal fun StageFilmLayers(
    stage: MediaStage,
    surface: @Composable () -> Unit,
    playbackReady: Boolean = true,
    playback: @Composable BoxScope.() -> Unit,
) {
    val mode = playerSurfaceMode(stage)
    Box(Modifier.fillMaxSize()) {
        if (mode != PlayerSurfaceMode.Hidden) surface()
        if (mode == PlayerSurfaceMode.VisiblePlayback && playbackReady) playback()
    }
}

/** The video surface's life, under `[surface]`: a cast should show one creation and no destruction until it ends. */
private object SurfaceLog : SurfaceHolder.Callback, View.OnAttachStateChangeListener {
    override fun surfaceCreated(holder: SurfaceHolder) {
        FlickLog.i("surface", "created")
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        FlickLog.i("surface", "changed w=$width h=$height format=$format")
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        FlickLog.i("surface", "destroyed")
    }

    override fun onViewAttachedToWindow(v: View) {
        FlickLog.i("surface", "view attached ${v.javaClass.simpleName}")
    }

    override fun onViewDetachedFromWindow(v: View) {
        FlickLog.i("surface", "view detached ${v.javaClass.simpleName}")
    }
}

/**
 * The Small/Medium/Large caption choice, shared between Compose state and the
 * detached [PlayerView], which lives outside composition. [scale] MULTIPLIES the
 * viewport-relative size the receiver already computes, so the platform caption
 * manager and the layout listeners keep governing the baseline.
 */
private class SubtitleSizePreference {
    var scale: Float = SubtitleSize.Medium.scale
        private set

    /** Non-null only while a subtitle view is attached, so no view is retained. */
    var reapply: (() -> Unit)? = null

    fun update(newScale: Float) {
        if (newScale == scale) return
        scale = newScale
        reapply?.invoke()
    }
}

@Composable
private fun PlayerSurface(
    controller: PlayerController,
    subtitleSizePreference: SubtitleSizePreference,
    onViewAvailable: (PlayerView) -> Unit,
    modifier: Modifier = Modifier,
) {
    // The film itself is the one unlabelled thing a screen reader would otherwise
    // find on the playback surface; the label belongs on the real surface, not only
    // on a test's stand-in for it.
    val surfaceDescription = stringResource(R.string.playback_surface_description)
    val turn = controller.surfaceTurn
    // A turned film is the ONLY one that leaves the `SurfaceView`, and the swap is
    // keyed rather than updated because `PlayerView` fixes its surface type in its
    // constructor: a different surface is a different view.
    //
    // Keyed on [SurfaceTurn.onTexture] rather than on the turn, so this happens AT MOST
    // ONCE per film and only ever in one direction. Changing a turn already in force
    // keys the same, and so does going back to zero — the view, its surface and the
    // player's binding all survive both. The return swap is not merely avoided as an
    // expense; it is the one that could not be made to work. See [SurfaceTurn.onTexture].
    val binding = remember { PlayerViewBinding() }
    key(turn.onTexture) {
        val turnedSurface = remember { TurnedVideoSurface() }
        AndroidView(
            modifier = modifier.semantics { contentDescription = surfaceDescription },
            factory = { ctx ->
                val view = if (turn.onTexture) inflateTurnedPlayerView(ctx) else PlayerView(ctx)
                view.apply {
                    useController = false
                    setKeepContentOnPlayerReset(true)
                    setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                    // media3's API 34 Compose workaround (androidx/media#1237, #2811)
                    // stays off, its default: on every surface resize it holds the
                    // whole window in a SurfaceSyncGroup until PlayerView next draws.
                    // On the Google TV Streamer that hold ran into the platform's
                    // 1000 ms timeout at the film's second videoSize, freezing the
                    // window through the handshake's reveal.
                    setEnableComposeSurfaceSyncWorkaround(false)
                    // FILL is what keeps a turn off the captions. `exo_subtitles`
                    // is a child of the same `exo_content_frame` as the video
                    // surface, so sizing that frame to the turned picture's aspect
                    // — media3's own long-deleted approach — would squeeze the
                    // captions into a portrait column beside it. Under FILL the
                    // frame is full-bleed, `PlayerView`'s own aspect-ratio updates
                    // are ignored rather than fought over, and the whole fit lives
                    // in the matrix instead; see [surfaceTurnTransform].
                    resizeMode = if (turn.onTexture) {
                        AspectRatioFrameLayout.RESIZE_MODE_FILL
                    } else {
                        AspectRatioFrameLayout.RESIZE_MODE_FIT
                    }
                    setBackgroundColor(FlickColor.CanvasPlayback.toArgb())
                    configureSubtitles(
                        ctx.getSystemService(CaptioningManager::class.java),
                        subtitleSizePreference,
                    )
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    turnedSurface.attach(this)
                    addOnAttachStateChangeListener(SurfaceLog)
                    (videoSurfaceView as? SurfaceView)?.holder?.addCallback(SurfaceLog)
                }.also(onViewAvailable)
            },
            // controller.player is Compose state — the view rebinds whenever the
            // ExoPlayer instance is recreated across stop/start cycles.
            update = { view ->
                binding.bind(view, controller.player)
                turnedSurface.carry(turn)
            },
            onRelease = { view ->
                binding.markStale(view)
                turnedSurface.detach()
            },
        )
    }
}

/**
 * Which `PlayerView` owns the player's video output, across a swap of the two.
 *
 * A view leaving composition must NOT unbind itself while it is still the output,
 * and the reason is a cost rather than a nicety: `PlayerView.setPlayer(null)`
 * clears the player's video surface, `ExoPlayerImpl` blocks on that detach, and
 * `MediaCodecVideoRenderer` may release the codec outright for want of a surface —
 * so clearing the old view before the new one binds turns a free surface swap into
 * a decoder teardown. Binding the new one FIRST is a single
 * `MediaCodec.setOutputSurface`, and the old view's clear afterwards is a no-op the
 * player itself refuses: `clearVideoSurfaceHolder` and `clearVideoTextureView` both
 * compare against the view it currently holds.
 *
 * So the outgoing view is only marked, and is unbound by whichever of the two
 * events lands second. When the playback surface leaves composition altogether the
 * mark is never collected, which is deliberate: there is no replacement to hand
 * the output to, and the player itself is released moments later.
 */
private class PlayerViewBinding {

    private var bound: PlayerView? = null
    private var stale: PlayerView? = null

    fun bind(view: PlayerView, player: Player?) {
        view.player = player
        bound = view
        stale?.takeIf { it !== view }?.player = null
        stale = null
    }

    fun markStale(view: PlayerView) {
        if (bound === view) stale = view else view.player = null
    }
}

/**
 * A null inflation root is right here rather than merely tolerated: `AndroidView`
 * has no parent to offer at construction, and the caller replaces the root's
 * layout params on the next line anyway.
 */
@Suppress("InflateParams")
private fun inflateTurnedPlayerView(context: Context): PlayerView =
    LayoutInflater.from(context).inflate(R.layout.player_view_turned, null) as PlayerView

/**
 * The turn a `TextureView` is carrying, kept in force across every layout the
 * player view performs on its own.
 *
 * The transform depends on the view's laid-out size, so it cannot be set once:
 * `PlayerView` re-measures its content frame whenever the video size changes, and
 * the first layout happens after the factory has returned. Hence the layout
 * listener, which is also what makes a turn correct on the frame it first appears
 * on rather than a frame later.
 *
 * Only the video surface is transformed. Rotating the `PlayerView` — or wrapping
 * the `AndroidView` in a `graphicsLayer` — would take media3's `SubtitleView` with
 * it and stand the captions on their side.
 */
private class TurnedVideoSurface {

    private var texture: TextureView? = null
    private var turn: SurfaceTurn = SurfaceTurn.NONE
    private val matrix = Matrix()

    private val onLayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> draw() }

    fun attach(view: PlayerView) {
        val texture = view.videoSurfaceView as? TextureView ?: return
        this.texture = texture
        texture.addOnLayoutChangeListener(onLayout)
    }

    fun detach() {
        texture?.removeOnLayoutChangeListener(onLayout)
        texture = null
    }

    fun carry(turn: SurfaceTurn) {
        this.turn = turn
        draw()
    }

    private fun draw() {
        val texture = texture ?: return
        val transform = surfaceTurnTransform(
            viewWidthPx = texture.width,
            viewHeightPx = texture.height,
            pictureWidthPx = turn.pictureWidthPx,
            pictureHeightPx = turn.pictureHeightPx,
            pixelWidthHeightRatio = turn.pixelWidthHeightRatio,
            turnDegrees = turn.degrees,
        )
        matrix.reset()
        matrix.postRotate(transform.rotationDegrees, transform.pivotX, transform.pivotY)
        matrix.postScale(transform.scaleX, transform.scaleY, transform.pivotX, transform.pivotY)
        texture.setTransform(matrix)
        // `setTransform` marks the matrix dirty but schedules no draw of its own,
        // and a turn changed on a paused film has no layout pass behind it.
        texture.invalidate()
    }
}

private fun PlayerView.configureSubtitles(
    captions: CaptioningManager?,
    sizePreference: SubtitleSizePreference,
) {
    val subtitles = subtitleView ?: return
    // Text cues use one Media3 cue window as the translucent plate. A partially
    // transparent BACKGROUND_COLOR is painted per glyph/run and overlaps into a
    // harsh near-opaque block. Bitmap subtitles (PGS/VobSub/etc.) have styling
    // baked into their pixels and remain unchanged as the safe fallback.
    subtitles.setApplyEmbeddedStyles(false)
    subtitles.setApplyEmbeddedFontSizes(false)
    // Embedded styles are off, so a null typeface here would leave cues on the
    // platform default — Roboto Regular (400), under the module's ten-foot weight
    // floor and a different family from every other glyph on screen. Media3 takes
    // an android.graphics.Typeface, not a Compose FontFamily, so the bundled face
    // is loaded from res/font directly.
    subtitles.setStyle(
        CaptionStyleCompat(
            AndroidColor.WHITE,
            AndroidColor.argb(SUBTITLE_GLYPH_BACKGROUND_ALPHA, 0, 0, 0),
            AndroidColor.argb(SUBTITLE_WINDOW_ALPHA, 0, 0, 0),
            CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW,
            AndroidColor.BLACK,
            ResourcesCompat.getFont(context, R.font.geist_semibold),
        ),
    )

    fun applyTextSize(captionScale: Float = if (captions?.isEnabled == true) captions.fontScale else 1f) {
        // The user's size choice multiplies the computed baseline; it never
        // replaces it, so the caption-manager scale keeps its authority.
        val baselineSp = reducedSubtitleTextSizeSp(
            viewHeightPx = subtitles.height,
            scaledDensity = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP,
                1f,
                subtitles.resources.displayMetrics,
            ),
            captionFontScale = captionScale,
            defaultTextSizeFraction = androidx.media3.ui.SubtitleView.DEFAULT_TEXT_SIZE_FRACTION,
        )
        subtitles.setFixedTextSize(
            TypedValue.COMPLEX_UNIT_SP,
            (baselineSp * sizePreference.scale).coerceAtLeast(1f),
        )
    }

    val captionListener = object : CaptioningManager.CaptioningChangeListener() {
        override fun onFontScaleChanged(fontScale: Float) {
            applyTextSize(if (captions?.isEnabled == true) fontScale else 1f)
        }
        override fun onEnabledChanged(enabled: Boolean) = applyTextSize()
    }
    val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyTextSize() }
    val configurationListener = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) = applyTextSize()
        @Suppress("OVERRIDE_DEPRECATION")
        override fun onLowMemory() = Unit
    }
    var listening = false
    fun startListening() {
        if (listening) return
        captions?.addCaptioningChangeListener(captionListener)
        subtitles.addOnLayoutChangeListener(layoutListener)
        subtitles.context.registerComponentCallbacks(configurationListener)
        // Bound to the same attach window as the platform listeners, so a
        // detached view is never re-measured and never retained.
        sizePreference.reapply = { applyTextSize() }
        listening = true
        applyTextSize()
    }
    fun stopListening() {
        if (!listening) return
        captions?.removeCaptioningChangeListener(captionListener)
        subtitles.removeOnLayoutChangeListener(layoutListener)
        subtitles.context.unregisterComponentCallbacks(configurationListener)
        sizePreference.reapply = null
        listening = false
    }
    subtitles.addOnAttachStateChangeListener(
        object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                startListening()
                applyTextSize()
            }

            override fun onViewDetachedFromWindow(view: View) = stopListening()
        },
    )
    if (subtitles.isAttachedToWindow) startListening()
}

private fun AndroidKeyEvent.toTvRemoteButton(): TvRemoteButton = when (keyCode) {
    AndroidKeyEvent.KEYCODE_DPAD_CENTER,
    AndroidKeyEvent.KEYCODE_ENTER,
    AndroidKeyEvent.KEYCODE_NUMPAD_ENTER,
    AndroidKeyEvent.KEYCODE_BUTTON_SELECT,
    AndroidKeyEvent.KEYCODE_BUTTON_A,
    AndroidKeyEvent.KEYCODE_BUTTON_START -> TvRemoteButton.Select
    AndroidKeyEvent.KEYCODE_DPAD_LEFT -> TvRemoteButton.Left
    AndroidKeyEvent.KEYCODE_DPAD_RIGHT -> TvRemoteButton.Right
    AndroidKeyEvent.KEYCODE_DPAD_UP -> TvRemoteButton.Up
    AndroidKeyEvent.KEYCODE_DPAD_DOWN -> TvRemoteButton.Down
    // Dedicated media keys intentionally fall through Activity.dispatchKeyEvent
    // to Media3's platform-backed MediaSession. Intercepting them here would
    // double-handle the same physical button.
    else -> TvRemoteButton.Other
}

internal enum class PlayerSurfaceMode { Hidden, CoveredConnecting, VisiblePlayback }

internal fun playerSurfaceMode(stage: MediaStage): PlayerSurfaceMode = when (stage) {
    is MediaStage.Checking, is MediaStage.Preparing -> PlayerSurfaceMode.CoveredConnecting
    is MediaStage.Active -> PlayerSurfaceMode.VisiblePlayback
    else -> PlayerSurfaceMode.Hidden
}

/**
 * Whether the root catcher must hold D-pad focus, i.e. whether the stage on screen
 * renders no focusable of its own.
 *
 * Playback with hidden chrome is the obvious case. The handshake is the other one:
 * it is a purely informational card, and `TvRemoteKeyPolicy` deliberately declines
 * to consume keys before playback is active — so without a catcher Compose would
 * have no focus owner at all and nothing to hand focus back from when the stage
 * advances. Idle, pair, settings and error all carry their own focusables.
 */
internal fun rootFocusCatcherEnabled(stage: MediaStage, chromeVisible: Boolean): Boolean = when (stage) {
    is MediaStage.Checking, is MediaStage.Preparing -> true
    is MediaStage.Active -> !chromeVisible
    else -> false
}

@Composable
private fun qualityInfo(s: DiagnosticsSnapshot): QualityInfo {
    val unavailable = stringResource(R.string.metrics_unavailable)
    // Honest quality read: real resolution + the HDR class actually being decoded
    // (never a hardcoded "Dolby Vision" for every stream). The class comes from
    // the one shared classifier, so this card and the transport's spec chip can
    // never disagree about the same frame — see [videoResolutionClass].
    val resolution = when (videoResolutionClass(s.width, s.height)) {
        VideoResolutionClass.Uhd -> stringResource(R.string.quality_resolution_4k)
        VideoResolutionClass.Qhd -> stringResource(R.string.quality_resolution_1440p)
        VideoResolutionClass.Fhd -> stringResource(R.string.quality_resolution_1080p)
        VideoResolutionClass.Hd -> stringResource(R.string.quality_resolution_720p)
        VideoResolutionClass.Sd -> stringResource(
            R.string.quality_resolution_lines,
            videoResolutionLines(s.width, s.height),
        )
        VideoResolutionClass.Unknown -> null
    }
    val hdr = when (s.hdrType) {
        HdrType.DOLBY_VISION -> stringResource(R.string.quality_dolby_vision)
        HdrType.HDR10 -> stringResource(R.string.quality_hdr10)
        HdrType.NONE -> null
    }
    val directPlay = stringResource(R.string.quality_direct_play)
    // One formatter for every throughput on screen: this card is up for 4.5 s
    // WITH the chrome, and a card reading "31 Mb/s" over a panel reading
    // "30.6 Mb/s" is two claims about one measurement.
    val mbps = if (s.bitrateEstimateBps > 0L) {
        stringResource(R.string.metrics_value_mbps, formatMbps(s.bitrateEstimateBps))
    } else {
        null
    }
    return QualityInfo(
        qualityLabel = listOfNotNull(resolution, hdr).joinToString(" · ").ifBlank { directPlay },
        decoder = s.decoderName ?: unavailable,
        throughput = listOfNotNull(mbps, s.wifiBand).joinToString(" · ").ifBlank { unavailable },
        // Unlit is the least this can claim: `bars` has no way to say "unmeasured",
        // and only QualityCard can drop the row.
        bars = wifiBars(s.wifiRssiDbm) ?: 0,
    )
}

/**
 * Wi-Fi bars, or null when the TV has no link to report. `wifiRssiDbm` is 0 both
 * on Ethernet and when the read fails, so an unguarded `>= -55` lights all four
 * bars for a radio that was never measured — the one fabricated reading on a card
 * whose whole job is to be believed.
 */
internal fun wifiBars(rssiDbm: Int): Int? = when {
    rssiDbm >= 0 -> null
    rssiDbm >= -55 -> 4
    rssiDbm >= -65 -> 3
    rssiDbm >= -75 -> 2
    else -> 1
}
