package com.flick.receiver.ui.screens

import com.flick.receiver.util.LogUiError
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.TargetBasedAnimation
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.tv.material3.Text
import com.flick.receiver.R
import com.flick.receiver.library.DoorbellFace
import com.flick.receiver.library.KnockReason
import com.flick.receiver.ui.components.FlickSwap
import com.flick.receiver.ui.components.FlickTvButton
import com.flick.receiver.ui.components.FocusBeaconHost
import com.flick.receiver.ui.components.LiveDot
import com.flick.receiver.ui.components.LocalShellRetained
import com.flick.receiver.ui.components.RollingGlyphs
import com.flick.receiver.ui.theme.BrandMark
import com.flick.receiver.ui.theme.FlickDimens
import com.flick.receiver.ui.theme.FlickMotion
import com.flick.receiver.ui.theme.FlickRoom
import com.flick.receiver.ui.theme.FlickSpace
import com.flick.receiver.ui.theme.FlickType
import com.flick.receiver.ui.theme.LocalReducedMotion
import com.flick.receiver.ui.theme.idleAmbientBackground
import com.flick.receiver.ui.theme.idleAmbientDrift
import com.flick.receiver.ui.theme.tvOverscanSafeArea
import kotlinx.coroutines.delay
import java.util.Date

/**
 * Idle's entrance: three children, each led by a sixth of the run — ~80 ms on the
 * entrance spring, the gap at which two corner rows read as arriving in order
 * rather than together.
 *
 * The brand mark is deliberately NOT among them. It is the one element idle, pair
 * and the playback chrome all carry, so it is what the shell exchanges these
 * surfaces around: it holds still at full size while the screen assembles itself
 * about it, which is the only way a screen-owned entrance can read as something
 * carried across rather than something that arrived with the screen.
 */
private const val IdleStageLead = 0.16f
private const val IdleStageCount = 3

/** The clock rises into place under the held mark. */
private val IdleClockRise = 10.dp

private fun idleStageProgress(progress: Float, index: Int): Float {
    val span = 1f - IdleStageLead * (IdleStageCount - 1)
    return ((progress - IdleStageLead * index) / span).coerceIn(0f, 1f)
}

/**
 * Entrance for one staged child, read inside the layer block. [settled] drops the
 * layer once the screen has arrived — idle is a screensaver the TV holds for
 * hours, and it may not keep compositing a transform that finished in the first
 * half second.
 */
private fun Modifier.idleStage(
    progress: () -> Float,
    index: Int,
    settled: Boolean,
    rise: Dp = 0.dp,
): Modifier = if (settled) {
    this
} else {
    graphicsLayer {
        val stage = idleStageProgress(progress(), index)
        alpha = stage
        translationY = (1f - stage) * rise.toPx()
    }
}

/** The hint under the paired line for each reason the TV could not wake the phone. */
private fun wakeHintText(reason: KnockReason): Int = when (reason) {
    KnockReason.GENERIC -> R.string.idle_wake_hint
    KnockReason.NOT_RUNNING -> R.string.idle_wake_hint_not_running
    KnockReason.NOT_FOUND -> R.string.idle_wake_hint_not_found
    KnockReason.REFUSED -> R.string.idle_wake_hint_refused
    KnockReason.NO_LINK -> R.string.idle_wake_hint_no_link
}

/** [doorbell] is QUIET unless the line speaks for a knock (WAKING or ASKING). */
private data class IdleLine(val label: String?, val doorbell: DoorbellFace)

/**
 * How often the idle wash's phase advances. The fastest pixel of the drift moves at most
 * 0.59 of an 8-bit step per second — at most 224 steps between brand blue and the canvas,
 * times the wash's 0.10 alpha, times a falloff that moves 0.26 per unit of phase, times
 * the 34 s eased curve's peak 0.101 phase per second — so a 12 Hz step is at most 0.05 of
 * one step, and every frame at 60 Hz redrew the full-screen shader for a fifth of that.
 */
internal const val IDLE_DRIFT_STEP_MS = 83L

/** A longer gap between steps is a pause, which the drift resumes from rather than skips. */
private const val IDLE_DRIFT_MAX_GAP_NANOS = 250_000_000L

/**
 * The drift's play time after a frame [frameGapNanos] past the last step, on an animator
 * [durationScale] like the one an infinite transition honours. A gap past
 * [IDLE_DRIFT_MAX_GAP_NANOS] counts as one step, so the bed never jumps across a pause.
 */
internal fun idleDriftPlayNanos(playNanos: Long, frameGapNanos: Long, durationScale: Float): Long {
    val gap = frameGapNanos.coerceIn(0L, IDLE_DRIFT_MAX_GAP_NANOS)
    return playNanos + if (durationScale > 0f) (gap / durationScale).toLong() else gap
}

/** [FlickMotion.idleDrift]'s phase curve, −1..1, sampled by play time. */
internal fun idleDriftCurve(): TargetBasedAnimation<Float, AnimationVector1D> =
    TargetBasedAnimation(FlickMotion.idleDrift(), Float.VectorConverter, -1f, 1f)

/**
 * The wash's phase on the same curve the infinite transition drew, written every
 * [IDLE_DRIFT_STEP_MS] instead of every frame. Read only in the draw phase, so each step
 * is one redraw of the bed and no recomposition.
 */
@Composable
private fun rememberIdleDriftPhase(): State<Float> {
    val phase = remember { mutableFloatStateOf(-1f) }
    LaunchedEffect(Unit) {
        val curve = idleDriftCurve()
        var playNanos = 0L
        // The infinite-animation frame is what lets UI tests treat this loop as the
        // infinite transition it replaces, and it waits out a stopped window.
        var lastFrame = withInfiniteAnimationFrameNanos { it }
        phase.floatValue = curve.getValueFromNanos(playNanos)
        while (true) {
            delay(IDLE_DRIFT_STEP_MS)
            val frame = withInfiniteAnimationFrameNanos { it }
            val scale = coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
            playNanos = idleDriftPlayNanos(playNanos, frame - lastFrame, scale)
            lastFrame = frame
            phase.floatValue = curve.getValueFromNanos(playNanos)
        }
    }
    return phase
}

private val IdleDotSize = 7.dp
private val IdleDotGap = 12.dp

/**
 * T2 · Idle — "ready to cast". Screensaver-grade standby on the ambient blue
 * wash (spec §5.6): the wash drifts, the clock runs, and the live dot marks the
 * paired phone. Focus rests on "Pair another phone".
 */
@Composable
fun IdleScreen(
    pairedLabel: String?,
    onPairAnother: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    doorbell: DoorbellFace = DoorbellFace.QUIET,
    doorbellReason: KnockReason = KnockReason.GENERIC,
    clockSource: () -> Long = System::currentTimeMillis,
) {
    val retained = LocalShellRetained.current
    val pairFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (!retained) runCatching { pairFocus.requestFocus() } }

    val reducedMotion = LocalReducedMotion.current
    // The phase the bed last drew, so a retained face can hold it with no jump once
    // its loop is disposed.
    val frozenPhase = remember { floatArrayOf(0f) }
    // The screen's ONE loop. Everything else here is a finite entrance.
    val driftPhase: State<Float>? = if (reducedMotion || retained) null else rememberIdleDriftPhase()

    val entranceSpec: FiniteAnimationSpec<Float> = FlickMotion.panelSpatial()
    val entrance = remember { Animatable(0f) }
    var entranceSettled by remember { mutableStateOf(false) }
    LaunchedEffect(reducedMotion) {
        if (reducedMotion) entrance.snapTo(1f) else entrance.animateTo(1f, entranceSpec)
        entranceSettled = true
    }
    val stage = { entrance.value }

    val clock = rememberIdleWallClock(clockSource)
    // A retained face is frozen: it keeps the time it held when retention began.
    val held = remember(retained) { clock }
    val shown = if (retained) held else clock
    // Only a one-minute step may roll. Any other jump (a clock or zone change)
    // re-keys the glyphs so the new time is drawn in the same frame, and so does
    // every return to the foreground, however small its step; a cut transition
    // would still draw the stale value for one frame. Written only in a
    // SideEffect, compared in composition.
    val clockMemory = remember { longArrayOf(shown.minute, 0L) } // [minute last composed, epoch]
    val clockStep = shown.minute - clockMemory[0]
    val clockEpoch = if (clockStep != 0L && clockStep != 1L) clockMemory[1] + 1 else clockMemory[1]
    SideEffect {
        clockMemory[0] = shown.minute
        clockMemory[1] = clockEpoch
    }

    Box(
        // The wash is full-bleed; everything drawn on it is not. The inset is on
        // the root rather than on each corner row so there is one of it.
        modifier = modifier
            .fillMaxSize()
            .then(
                when {
                    reducedMotion -> Modifier.idleAmbientBackground()
                    driftPhase == null -> Modifier.idleAmbientDrift { frozenPhase[0] }
                    else -> Modifier.idleAmbientDrift {
                        driftPhase.value.also { frozenPhase[0] = it }
                    }
                },
            )
            .tvOverscanSafeArea(),
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            // The constant. Held, never staged — see [IdleStageCount].
            BrandMark(size = 58.dp, tint = FlickRoom.PrimaryOnDark)
            key(clockEpoch, shown.returns) {
                RollingGlyphs(
                    text = shown.text,
                    style = FlickType.monoTabular(sizeSp = 44, weight = FontWeight.SemiBold),
                    color = FlickRoom.OnSurface,
                    semanticsText = shown.text,
                    contentAlignment = Alignment.TopCenter,
                    modifier = Modifier
                        .padding(top = FlickSpace.Lg)
                        .idleStage(stage, index = 0, settled = entranceSettled, rise = IdleClockRise),
                )
            }
        }

        Column(
            // Held off the safe-area floor by the same reserve as the buttons
            // opposite, so the two bottom rows still read off one line.
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(bottom = FlickDimens.FocusRingReserve)
                // Wraps the wake hint short of the buttons in the opposite corner.
                .widthIn(max = 440.dp)
                .idleStage(stage, index = 1, settled = entranceSettled),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(IdleDotGap),
            ) {
                // Static: the dot reports that a phone is paired, which is not an
                // event, and the drifting wash is this screen's one moving thing.
                LiveDot(color = FlickRoom.Live, size = IdleDotSize)
                val lineFace = if (doorbell == DoorbellFace.WAKING || doorbell == DoorbellFace.ASKING) doorbell else DoorbellFace.QUIET
                FlickSwap(target = IdleLine(pairedLabel, lineFace), label = "idlePaired") { line ->
                    Text(
                        text = when {
                            line.doorbell == DoorbellFace.WAKING -> stringResource(R.string.idle_waking)
                            line.doorbell == DoorbellFace.ASKING -> stringResource(R.string.idle_asking)
                            line.label != null -> stringResource(R.string.idle_paired_with, line.label)
                            else -> stringResource(R.string.idle_ready)
                        },
                        style = FlickType.body(sizeSp = 16),
                        color = FlickRoom.OnSurfaceDim,
                    )
                }
            }
            // Below the dot's line, not beside it: the dot speaks for the pairing,
            // never for the warning.
            val hint = if (doorbell == DoorbellFace.UNANSWERED) doorbellReason else null
            if (hint != null) LogUiError(where = "idle", what = wakeHintText(hint))
            FlickSwap(target = hint, label = "idleWakeHint") { why ->
                if (why != null) {
                    Text(
                        text = stringResource(wakeHintText(why)),
                        style = FlickType.body(sizeSp = 14),
                        color = FlickRoom.OnSurfaceDim,
                        modifier = Modifier.padding(start = IdleDotSize + IdleDotGap),
                    )
                }
            }
        }

        FocusBeaconHost(
            // A focused pill's ring is painted outside its bounds, and these two
            // sit in the corner of the safe area — the reserve is the ring's room.
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(
                    end = FlickDimens.FocusRingReserve,
                    bottom = FlickDimens.FocusRingReserve,
                )
                .idleStage(stage, index = 2, settled = entranceSettled),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(FlickSpace.Md)) {
                FlickTvButton(
                    onClick = onOpenSettings,
                    contentPadding = FlickDimens.ControlPadding,
                ) {
                    Text(
                        text = stringResource(R.string.idle_settings),
                        style = FlickType.body(sizeSp = 16),
                        color = FlickRoom.OnSurfaceDim,
                    )
                }
                FlickTvButton(
                    onClick = onPairAnother,
                    focusRequester = pairFocus,
                    contentPadding = FlickDimens.ControlPadding,
                ) {
                    Text(
                        text = stringResource(R.string.idle_pair_another),
                        style = FlickType.body(sizeSp = 16),
                        color = FlickRoom.OnSurface,
                    )
                }
            }
        }
    }
}

/**
 * The real device time in the TV's own 12-/24-hour setting, re-read on each minute
 * boundary. `DateFormat.getTimeFormat` is the only source that honours the
 * platform toggle — a hardcoded pattern would disagree with the playback chrome
 * clock on a 12-hour TV.
 */
@Composable
private fun rememberIdleWallClock(source: () -> Long): WallClockReading {
    val context = LocalContext.current
    val formatter = remember(context) { android.text.format.DateFormat.getTimeFormat(context) }
    var nowMs by remember { mutableStateOf(source()) }
    var returns by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    // A frozen process runs no ticker, so the first frame after a return re-reads
    // the time and is drawn fresh rather than rolled.
    LifecycleEventEffect(Lifecycle.Event.ON_START) {
        nowMs = source()
        returns++
    }
    LaunchedEffect(source, lifecycleOwner) {
        // Started only: composition runs while stopped but frames do not, so a
        // minute composed then would start a roll that plays on return.
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                delay(60_000L - source() % 60_000L)
                nowMs = source()
            }
        }
    }
    return remember(formatter, nowMs, returns) {
        WallClockReading(
            text = formatter.format(Date(nowMs)),
            minute = nowMs / 60_000L,
            returns = returns,
        )
    }
}

private data class WallClockReading(val text: String, val minute: Long, val returns: Int)
