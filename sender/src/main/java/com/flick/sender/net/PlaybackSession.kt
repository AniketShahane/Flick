package com.flick.sender.net

import android.os.SystemClock
import com.flick.sender.model.PlaybackPhase
import com.flick.sender.model.PlaybackUiState
import com.flick.sender.model.VideoRotation
import com.flick.sender.util.FlickLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * The hero's brain (design Part 4 + control-channel.md §4): one session clock held
 * as two numbers. [PlaybackUiState.targetMs] is the optimistic head the thumb
 * drives; [PlaybackUiState.confirmedMs] is the last TV-reported position that
 * trails. While a seek is in flight the head **leads** and the ghost **chases**;
 * when they collapse the session reconciles and fires a shared Spark pulse. When
 * idle, the head follows the TV so a cross-surface pause/seek mirrors on the phone.
 *
 * Commands go out through [ControlClient]; absolute-valued verbs (`seek posMs`,
 * `setVolume level`, `setAudioDelay delayMs`) are idempotent so reordering can't corrupt
 * the position, the level or the nudge.
 *
 * The scope carries the one thing here that waits: the quiet period a run of ±10s taps
 * commits on. It is the caller's application scope — main-confined, which is what makes
 * every plain field below safe to touch from both a tap and a frame, and outliving the
 * remote screen, which is what lets a run land after the user has left it.
 */
class PlaybackSession(
    private val control: ControlClient,
    private val scope: CoroutineScope,
    private val fallbackTitle: String = GENERIC_TITLE,
) {
    private var castId: String? = null

    private val _state = MutableStateFlow(PlaybackUiState())
    val state: StateFlow<PlaybackUiState> = _state.asStateFlow()

    /**
     * Republished on every accepted `state` frame, including one [state] swallows as equal:
     * a TV repeating one position is exactly the evidence the phone's local playhead must
     * stop on. Written before [state]: a playhead that sees the new stamp first holds for
     * the moment until the position follows, while one that saw a late frame's position
     * first would step back to it.
     */
    private val _frames = MutableStateFlow(StateFrameStamp())
    val frames: StateFlow<StateFrameStamp> = _frames.asStateFlow()

    /**
     * The A/V nudge in force for the cast being driven, in the sign [AudioDelayPolicy]
     * fixes. It is deliberately NOT part of [PlaybackUiState]: no `state` frame carries
     * it and the TV never reports it back, so this phone is the source of truth for what
     * is displayed — and putting it in the clock's own value would republish it with every
     * frame to say nothing new.
     */
    private val _audioDelayMs = MutableStateFlow(AudioDelayPolicy.IN_SYNC_MS)
    val audioDelayMs: StateFlow<Int> = _audioDelayMs.asStateFlow()

    /** The run of absolute values a move too large for one frame is being walked as. */
    private var audioDelayWalk: Job? = null

    /**
     * The last offset that was ASKED for, which is not what [audioDelayMs] reads while a
     * walk is still crossing the distance to it.
     *
     * Anything that has to record what the viewer chose reads this rather than the value
     * on screen: a cast torn down mid-walk would otherwise be remembered at whichever hop
     * the run had reached, which is a value nobody picked and the TV never finished
     * applying either.
     */
    private var audioDelayTarget = AudioDelayPolicy.IN_SYNC_MS
    val audioDelayTargetMs: Int get() = audioDelayTarget

    private val audioPicker = AudioTrackPicker { SystemClock.elapsedRealtime() }
    private var audioTrackTimeout: Job? = null

    /**
     * The TV's audio tracks for the cast being driven, or null while this phone holds no
     * listing for it — an un-updated TV, a film still loading, or no cast at all. Null is
     * also the state in which [setAudioTrack] sends nothing.
     */
    private val _audioTracks = MutableStateFlow<AudioTracksUi?>(null)
    val audioTracks: StateFlow<AudioTracksUi?> = _audioTracks.asStateFlow()

    /** Haptic cues for the hand (grip/detent/edge/snap/confirm). */
    val haptics = MutableSharedFlow<HapticCue>(extraBufferCapacity = 16)

    /** Emitted the instant ghost & target reconcile — drives the Spark pulse ring. */
    val pulses = MutableSharedFlow<Unit>(extraBufferCapacity = 8)

    private var lastSeq = -1L
    private var lastSeekAtMs = 0L
    // When any seek last went to the wire, for [SeekPolicy.seekedRecently]. Kept across
    // casts: it only ever delays a leading seek, never drops one.
    private var lastWireSeekAtMs = 0L
    private var lastConfirmedAtMs = 0L
    private val scrubFeel = ScrubFeel()

    // Where the head was when the finger went down, the last target a drag actually put
    // on the wire (null: none yet this gesture) and when it left, and whether the touch
    // cancelled a tap run whose seek never left — together they decide what letting go
    // owes the TV.
    private var scrubOriginMs = 0L
    private var scrubLastSentMs: Long? = null
    private var scrubLastSentAtMs = 0L
    private var scrubSeekOwed = false

    private var seekPending = false
    private var seekPendingSinceMs = 0L

    // A locally-commanded play/pause is optimistic; hold that value against stale
    // in-flight `state` frames (sampled up to ~100ms before the TV applied the verb)
    // until the TV echoes the commanded value or the grace window lapses — otherwise
    // the morphing button double-flickers and fires 2–3 spurious CONFIRM haptics.
    private var playPending = false
    private var playPendingSinceMs = 0L
    private var playCommanded = false

    // The play state the viewer last chose or the TV last settled in, which is what a drag
    // re-sends when it ends. Not [PlaybackUiState.playing]: the TV reports `isPlaying`,
    // false while buffering, so a drag begun during a rebuffer would end by pausing.
    private var intendsPlaying = false

    // A run of ±10s taps is one intent, so the head accumulates locally and one absolute
    // seek leaves when the tapping stops. One seek per tap made the TV flush its decoder
    // and refill from a new byte offset for every tap — three fills to move thirty seconds,
    // each of them the buffering face over the transport the user was reaching for. A run
    // that opens forward also sends its first tap at once; [SkipRun] says why.
    private val skipBurst = SkipBurstTimer(scope) { commitSkipBurst() }
    private val skipRun = SkipRun()

    // --- commands ----------------------------------------------------------

    /**
     * A fresh control session opened (connect/resume): drop the stale `seq` watermark
     * so `state` frames from a restarted TV (whose seq counter restarts near 0) aren't
     * discarded as stale until the next loadMedia. Idempotent; safe on every connect.
     */
    fun onConnected() {
        lastSeq = -1L
    }

    /**
     * False means the load provably never left this phone — see [ControlClient.send]. It
     * is the difference between a TV that stayed silent and a command that was never
     * asked of it, and the startup path is the one caller that must not wait to find out.
     */
    fun loadMedia(castId: String, url: String, title: String, durationMs: Long, startMs: Long): Boolean {
        val safeTitle = ControlProtocolV2.normalizedLabel(title, 200) ?: fallbackTitle
        // Per cast, and only per cast. A subtitle swap re-loads the SAME castId, and the
        // nudge the user dialled in belongs to the film they are still watching — so a
        // walk still in flight across that swap is left to land. Across a cast boundary
        // it is cancelled instead: every frame it has left carries whatever castId is
        // current, and a previous film's target is not a thing to aim this one at. The
        // receiver drops its own copy on the same boundary, which is what keeps the two
        // in step with no echo on the wire.
        if (this.castId != castId) {
            audioDelayWalk?.cancel()
            audioDelayWalk = null
            _audioDelayMs.value = AudioDelayPolicy.IN_SYNC_MS
            audioDelayTarget = AudioDelayPolicy.IN_SYNC_MS
            audioTrackTimeout?.cancel()
            audioTrackTimeout = null
        }
        // The same per-cast rule for the track listing: a subtitle swap re-loads this cast
        // on the same TV, which keeps its tracks and the viewer's choice among them.
        audioPicker.onLoad(castId)
        publishAudioTracks()
        this.castId = castId
        lastSeq = -1L
        seekPending = false
        playPending = false
        intendsPlaying = true
        resetScrubGesture(startMs)
        // A queued seek belongs to the cast it was tapped on and must never land against
        // this one; the fresh state below drops the run's head with it.
        skipBurst.cancel()
        skipRun.close()
        _frames.value = StateFrameStamp()
        _state.value = PlaybackUiState(
            title = safeTitle,
            durationMs = durationMs,
            targetMs = startMs,
            confirmedMs = startMs,
            playing = true,
            phase = PlaybackPhase.BUFFERING,
            // Stated rather than defaulted: this is the seed that makes the phone's
            // selection agree with the receiver, which resets to Auto per cast.
            rotation = VideoRotation.Auto,
        )
        return control.send(
            cmd("loadMedia", castId)
                .put("url", url)
                .put("title", safeTitle)
                .put("durationMs", durationMs)
                .put("startMs", startMs),
        )
    }

    /**
     * Re-issue the load of the cast already being driven, over a control connection that
     * replaced the one it started on.
     *
     * Unlike [loadMedia] nothing the viewer sees is reset: a receiver that re-adopts its
     * orphaned cast never stopped playing, and the `state` feed it resumes — every 100 ms
     * around a change or a command, about once a second otherwise — is what moves the
     * clock. Only the `seq` watermark goes, because a receiver that instead starts the film
     * afresh at [startMs] restarts that counter.
     */
    fun reloadLive(castId: String, url: String, title: String, durationMs: Long, startMs: Long): Boolean {
        if (this.castId != castId) return false
        lastSeq = -1L
        audioPicker.onReattach()
        val safeTitle = ControlProtocolV2.normalizedLabel(title, 200) ?: fallbackTitle
        return control.send(
            cmd("loadMedia", castId)
                .put("url", url)
                .put("title", safeTitle)
                .put("durationMs", durationMs)
                .put("startMs", startMs),
        )
    }

    /**
     * The receiver answered [reloadLive] by starting the film afresh, which resets its
     * rotation to Auto as every new cast does; [reloadLive] left the held selection alone.
     */
    fun onRestartedByReload() {
        _state.update { it.copy(rotation = VideoRotation.Auto) }
    }

    fun togglePlayPause() {
        val next = !_state.value.playing
        playCommanded = next
        intendsPlaying = next
        playPending = true
        playPendingSinceMs = SystemClock.elapsedRealtime()
        _state.update { it.copy(playing = next) }
        control.send(cmd(if (next) "play" else "pause"))
        haptics.tryEmit(HapticCue.CONFIRM)
    }

    /**
     * One ±10s tap. It moves the head and the timecode at once. The tap that opens a
     * forward run also seeks at once ([SkipRun]); every other tap waits for the tapping to
     * stop ([SeekPolicy.QUIET_WINDOW_MS]), so the user can keep tapping to wherever they
     * meant and pay for one refill instead of one per tap.
     */
    fun skip(deltaMs: Long) {
        val s = _state.value
        val next = SeekPolicy.skipTarget(s.targetMs, deltaMs, s.durationMs)
        _state.update { it.copy(targetMs = next, skipping = true) }
        // With no cast to name the run waits as it always did: a seek with no castId is
        // malformed, and the TV closes the socket on it.
        if (castId != null) {
            val seekedRecently = SeekPolicy.seekedRecently(lastWireSeekAtMs, SystemClock.elapsedRealtime())
            skipRun.tap(
                opensRun = !s.skipping,
                deltaMs = deltaMs,
                targetMs = next,
                scrubbing = s.scrubbing,
                seekedRecently = seekedRecently,
            )?.let { beginSeek(it) }
        }
        skipBurst.arm()
        haptics.tryEmit(HapticCue.CONFIRM)
    }

    /**
     * The end of a tap run: one absolute seek (idempotent, so it survives reordering) for
     * wherever the head ended up, issued through the same [beginSeek] every other seek
     * takes so no part of reconcile is special-cased for this path.
     *
     * The state is the authority on whether a seek is still owed: a window that elapses
     * after a scrub, a new cast or a stop has nothing left to commit. A run whose leading
     * seek already carries the head's target sends nothing more: that seek is still the
     * pending one (or has landed), and its reconcile is unchanged.
     */
    private fun commitSkipBurst() {
        if (!_state.value.skipping) return
        // The TV reads two seeks inside its drag window as a drag and freezes the picture to
        // scrub, so the run's seek keeps the same spacing behind the last one a leading seek
        // keeps. This also holds the commit a screen leaving spends, which the session outlives.
        val spacingLeftMs = SeekPolicy.spacingLeftMs(lastWireSeekAtMs, SystemClock.elapsedRealtime())
        if (spacingLeftMs > 0L && skipRun.owes(_state.value.targetMs)) {
            skipBurst.arm(spacingLeftMs)
            return
        }
        _state.update { it.copy(skipping = false) }
        val target = _state.value.targetMs
        val owed = skipRun.owes(target)
        skipRun.close()
        if (owed) beginSeek(target)
    }

    /**
     * Land a run that is still accumulating, now. The remote spends this when it leaves the
     * screen: those taps were already paid out on a head the user watched move, so the seek
     * is owed either way — this only keeps it from arriving after the screen it was made on.
     * A seek that went out moments ago still holds it for the rest of the spacing.
     */
    fun commitPendingSkip() = skipBurst.commitNow()

    fun scrubStart() {
        // A drag supersedes a tap run: without cancelling here, both mechanisms would send
        // a seek for what the user experienced as one gesture. The run's seek is still owed
        // by the release, even one that never moves the head.
        skipBurst.cancel()
        val owed = _state.value.skipping && skipRun.owes(_state.value.targetMs)
        skipRun.close()
        _state.update { it.copy(scrubbing = true, skipping = false) }
        val s = _state.value
        resetScrubGesture(s.targetMs)
        scrubSeekOwed = owed
        scrubFeel.start(s.targetMs, s.durationMs, SystemClock.elapsedRealtime())
        haptics.tryEmit(HapticCue.GRIP)
    }

    fun scrubTo(fraction: Float) {
        val s = _state.value
        if (s.durationMs <= 0L) return
        val next = SeekPolicy.scrubTarget(fraction, s.durationMs)
        val now = SystemClock.elapsedRealtime()
        scrubFeel.move(next, s.durationMs, now)?.let { haptics.tryEmit(it) }
        // Read before this move's seek is sent: the TV has not answered that one yet.
        val syncing = control.frameRhythm.syncing(now, lastConfirmedAtMs)
        _state.update { it.copy(targetMs = next, syncing = syncing) }
        // A repeat of the last landing is not sent and does not spend the throttle, so the
        // next real move is not held back by a seek that never left.
        if (next != scrubLastSentMs && now - lastSeekAtMs >= SEEK_THROTTLE_MS) {
            lastSeekAtMs = now
            if (sendSeek(next)) {
                scrubLastSentMs = next
                scrubLastSentAtMs = now
            }
        }
    }

    fun scrubEnd() {
        val target = _state.value.targetMs
        _state.update { it.copy(scrubbing = false) }
        // The bar is disposed when a cast ends under the finger, so this can arrive after
        // clear(): a seek with no castId is malformed and the TV closes the socket on it.
        if (castId == null) {
            resetScrubGesture(0L)
            return
        }
        val now = SystemClock.elapsedRealtime()
        val release = SeekPolicy.scrubRelease(
            originMs = scrubOriginMs,
            lastSentMs = scrubLastSentMs,
            lastSentAgoMs = now - scrubLastSentAtMs,
            targetMs = target,
            seekOwed = scrubSeekOwed,
        )
        resetScrubGesture(target)
        if (!release.marker) return
        if (release.seek) sendSeek(target)
        // A seek armed before the drag would otherwise hold the head on this target while
        // the TV plays on from it.
        seekPending = release.awaitTv
        seekPendingSinceMs = now
        // The end-of-drag marker. Both verbs are idempotent on every TV, so it is not a
        // command the viewer gave: no optimistic state, no pending hold, no CONFIRM.
        control.send(cmd(if (intendsPlaying) "play" else "pause"))
        haptics.tryEmit(HapticCue.SNAP)
    }

    private fun resetScrubGesture(originMs: Long) {
        scrubOriginMs = originMs
        scrubLastSentMs = null
        scrubLastSentAtMs = 0L
        scrubSeekOwed = false
    }

    /**
     * One absolute seek from a surface that has no gesture to track — the media
     * notification's scrubber, which reports where the thumb was let go and nothing
     * before it. [scrubStart]/[scrubTo]/[scrubEnd] are a drag's three halves and would
     * send that one landing twice; this is the [beginSeek] all of them end on, taken once.
     *
     * A drag or a tap run already in flight is superseded exactly as [scrubStart]
     * supersedes a run: the user pointed somewhere newer, and both mechanisms sending a
     * seek for what was one intent is the thing the burst timer exists to prevent.
     */
    fun seekTo(positionMs: Long) {
        skipBurst.cancel()
        skipRun.close()
        val target = SeekPolicy.seekTarget(positionMs, _state.value.durationMs)
        _state.update { it.copy(scrubbing = false, skipping = false) }
        beginSeek(target)
        haptics.tryEmit(HapticCue.SNAP)
    }

    fun setVolume(level: Float) {
        val v = level.coerceIn(0f, 1f)
        _state.update { it.copy(volume = v) }
        control.send(cmd("setVolume").put("level", v.toDouble()))
    }

    /**
     * Turn the picture on the TV. Idempotent like every other absolute-valued verb,
     * so reordering cannot leave the film on its side.
     *
     * The selection is held optimistically — the same way [togglePlayPause] holds a
     * commanded play state — because no TV frame reports it back: [PlaybackUiState.rotation]
     * says why the `state` frame must not grow a field for it. [loadMedia] reseeds it
     * to Auto, which is the reset the receiver performs for every new cast.
     *
     * A frame with no `castId` is malformed, and a malformed frame costs the whole
     * control socket, so a verb with no cast to name is not sent at all.
     */
    fun setRotation(choice: VideoRotation) {
        val cast = castId ?: run {
            FlickLog.w("cast", "setRotation drop reason=no_cast choice=$choice")
            return
        }
        // Deliberately NOT deduped against the held selection. That selection is
        // optimistic — the TV's own panel can have moved the picture since — so it is
        // not evidence about the film and must not be allowed to decide what goes out.
        // Re-asserting costs nothing anyway: the receiver no-ops an unchanged choice,
        // and again an unchanged effective rotation, so nothing re-prepares unless the
        // picture really has to turn.
        val (field, value) = ControlProtocolV2.rotationField(choice)
        // The send is what decides whether the turn happened, so it runs BEFORE the
        // selection is recorded and before anything is logged as asked for. A frame that
        // never reached a socket would otherwise leave the phone holding a rotation the
        // TV was never told about, under a log line saying it had been — and these lines
        // are read to decide whether a turn that did not happen was lost on the phone or
        // ignored by the TV, which is the one question a false "sent" answers backwards.
        if (!control.send(cmd("setRotation", cast).put(field, value))) {
            // `send` has already named the transport reason; this names the turn.
            FlickLog.w("cast", "setRotation drop castIdFp=${FlickLog.fp(cast)} choice=$choice $field=$value")
            return
        }
        _state.update { it.copy(rotation = choice) }
        // Logged per field rather than by dumping the frame, which is the redaction
        // contract, and logged HERE rather than at the button because nothing on this
        // verb comes back: no ack, no state field, and a receiver that refuses it drops
        // the socket instead of answering. The chosen shape and the value that carries
        // it are the only evidence this phone can offer that the turn was ever asked for.
        FlickLog.i("cast", "setRotation castIdFp=${FlickLog.fp(cast)} choice=$choice $field=$value")
    }

    /**
     * Nudge the audio against the picture. Absolute-valued like every other verb here, so
     * a run of nudges is a stream of complete values: nothing accumulates on the wire, and
     * whichever one lands last is the one in force however they were reordered.
     *
     * A large move is WALKED rather than sent whole. Steady state costs the TV nothing in
     * either direction, but a change is paid for once by the picture in proportion to its
     * size, and past half a second the receiver's player abandons decoded buffers forward
     * to the next keyframe — a visible skip. So no single frame moves the picture by more
     * than [AudioDelayPolicy.MAX_JUMP_MS], and anything further arrives as a short run of
     * absolute values at [AudioDelayPolicy.WALK_INTERVAL_MS] a hop instead: bound to bound
     * across the whole ten-second range that is 40 frames landing inside 1.6 s, at the
     * same 25 a second the narrower range burst at. A stepper press and any drag short of
     * a flick are already inside that bound and go out in one frame, unwalked.
     *
     * Latest-wins, like the seek throttle: a new target cancels the walk in flight and is
     * approached from wherever that walk had reached, never from where it was aimed.
     */
    fun setAudioDelay(delayMs: Int) {
        val target = AudioDelayPolicy.clamp(delayMs)
        audioDelayTarget = target
        audioDelayWalk?.cancel()
        // No cast, no picture to protect and no frame to send — the walk exists only for
        // the TV's sake, so with no TV in it the value simply arrives.
        if (castId == null) {
            _audioDelayMs.value = target
            return
        }
        // The first hop is inline rather than launched: the scope is main-confined but a
        // launch is still dispatched, and a control under the finger must not wait a
        // frame to answer.
        val first = AudioDelayPolicy.approach(_audioDelayMs.value, target)
        emitAudioDelay(first)
        if (first == target) return
        audioDelayWalk = scope.launch {
            var value = first
            while (value != target) {
                delay(AudioDelayPolicy.WALK_INTERVAL_MS)
                value = AudioDelayPolicy.approach(value, target)
                emitAudioDelay(value)
            }
        }
    }

    /**
     * Put the nudge a previous viewing of this film settled on back in force, as ONE
     * frame rather than a walk.
     *
     * [setAudioDelay] walks a large move because a change of offset is paid for by the
     * picture that is ALREADY on screen: past half a second late the receiver's player
     * abandons decoded buffers forward to the next keyframe, which is a visible skip. A
     * cast that has only just been loaded has rendered nothing yet, so there is no such
     * picture to protect — and forty frames spread over 1.6 s would only mean the first
     * frame the viewer does see could still be arriving at the offset they already chose.
     *
     * It must land AFTER [loadMedia], which is what resets both ends of the wire to
     * in-sync for a genuinely new cast. Sent before, it would be the value that is reset.
     */
    fun applyRememberedAudioDelay(delayMs: Int) {
        audioDelayWalk?.cancel()
        audioDelayWalk = null
        audioDelayTarget = AudioDelayPolicy.clamp(delayMs)
        emitAudioDelay(audioDelayTarget)
    }

    private fun emitAudioDelay(value: Int) {
        _audioDelayMs.value = value
        // The frame has no castId-less form and there is nothing for a TV to nudge when
        // no cast owns it. The value is still held, because the phone is what displays it.
        val id = castId ?: return
        control.send(cmd("setAudioDelay", id).put("delayMs", value))
    }

    /** One stepper press: [later] moves the audio behind the picture, otherwise ahead of it. */
    fun nudgeAudioDelay(later: Boolean) {
        val current = _audioDelayMs.value
        setAudioDelay(
            if (later) AudioDelayPolicy.stepUp(current) else AudioDelayPolicy.stepDown(current),
        )
    }

    fun resetAudioDelay() = setAudioDelay(AudioDelayPolicy.IN_SYNC_MS)

    fun stop() {
        control.send(cmd("stop"))
        clear()
    }

    fun clear() {
        castId = null
        seekPending = false
        playPending = false
        intendsPlaying = false
        resetScrubGesture(0L)
        skipBurst.cancel()
        skipRun.close()
        audioDelayWalk?.cancel()
        audioDelayWalk = null
        lastSeq = -1L
        _frames.value = StateFrameStamp()
        _state.value = PlaybackUiState()
        _audioDelayMs.value = AudioDelayPolicy.IN_SYNC_MS
        audioDelayTarget = AudioDelayPolicy.IN_SYNC_MS
        audioTrackTimeout?.cancel()
        audioTrackTimeout = null
        audioPicker.clear()
        publishAudioTracks()
    }

    /**
     * Ask the TV to play the audio track at [index] of its listing.
     *
     * Sent ONLY while this phone holds a listing for the current cast that offers [index]
     * as playable. That listing is the whole of the protection for a TV that predates the
     * verb — `capabilities` is frozen and cannot say — because such a TV never sends one,
     * and receiving the verb would cost it the control socket. Everything refused here is
     * logged, since a pick that silently went nowhere is otherwise indistinguishable from a
     * TV that ignored it.
     *
     * The row stays pending until a listing shows [index] selected, or for
     * [AudioTrackPicker.PENDING_TIMEOUT_MS], after which the sheet says the TV did not switch.
     */
    fun setAudioTrack(index: Int, via: AudioTrackVia, force: Boolean = false): Boolean {
        val send = when (val decision = audioPicker.request(index, force)) {
            is AudioTrackPicker.Request.Refused -> {
                FlickLog.w("cast", "audioTrack drop reason=${decision.reason} index=$index via=${via.wire}")
                return false
            }
            is AudioTrackPicker.Request.Send -> decision
        }
        if (!control.send(cmd("setAudioTrack", send.castId).put("index", index))) {
            FlickLog.w("cast", "audioTrack drop reason=not_sent castIdFp=${FlickLog.fp(send.castId)} ${send.track.logFields()} via=${via.wire}")
            return false
        }
        val token = audioPicker.markPending(index, via)
        FlickLog.i("cast", "audioTrack select castIdFp=${FlickLog.fp(send.castId)} ${send.track.logFields()} via=${via.wire}")
        publishAudioTracks()
        audioTrackTimeout?.cancel()
        audioTrackTimeout = scope.launch {
            delay(AudioTrackPicker.PENDING_TIMEOUT_MS)
            if (audioPicker.expire(token)) {
                FlickLog.w("cast", "audioTrack unconfirmed castIdFp=${FlickLog.fp(send.castId)} index=$index via=${via.wire}")
                publishAudioTracks()
            }
        }
        return true
    }

    /**
     * A TV that restarted the film from scratch starts on its own default track. The
     * choice the viewer had confirmed this cast is asked for again — forced, because the
     * listing held from before the restart may still show it selected.
     */
    fun reassertAudioTrack() {
        val chosen = audioPicker.chosen ?: return
        setAudioTrack(chosen, AudioTrackVia.REATTACH, force = true)
    }

    /** The reattach is settled; a listing that answers it is still read as a baseline for a moment. */
    fun onReattachFinished() {
        audioPicker.onReattachFinished()
    }

    fun dismissAudioTrackNotice() {
        audioPicker.dismissNotice()
        publishAudioTracks()
    }

    /**
     * One `audioTracks` frame; null when it was not for the cast being driven. The caller
     * owns the memory, so what the listing meant is handed back rather than acted on here.
     */
    internal fun onAudioTracksFrame(obj: JSONObject): AudioTrackPicker.Listing? {
        val frameCastId = obj.optString("castId", "")
        val tracks = AudioTracksWire.tracks(obj) ?: return null
        val outcome = audioPicker.onListing(frameCastId, tracks) ?: return null
        if (outcome.pendingResolved) {
            audioTrackTimeout?.cancel()
            audioTrackTimeout = null
        }
        val selected = tracks.firstOrNull { it.selected }
        FlickLog.i(
            "cast",
            "audioTracks castIdFp=${FlickLog.fp(frameCastId)} n=${tracks.size} sel=${selected?.index ?: -1} " +
                "ok=${tracks.count { it.ok }} first=${outcome.first} confirmed=${outcome.confirmed?.index ?: -1}" +
                (outcome.confirmedVia?.let { " via=$it" } ?: ""),
        )
        publishAudioTracks()
        return outcome
    }

    private fun publishAudioTracks() {
        _audioTracks.value = audioPicker.ui
    }

    // --- TV → phone --------------------------------------------------------

    /** Feed one decoded TV frame. Drops stale `state` by [seq]. */
    fun onFrame(obj: JSONObject) {
        val frameCastId = obj.optString("castId", "")
        if (frameCastId.isNotEmpty() && frameCastId != castId) return
        when (obj.optString("t")) {
            "state" -> onStateFrame(obj)
            "error" -> _state.update { it.copy(phase = PlaybackPhase.ERROR) }
            // "pong" is liveness only; ignored here.
        }
    }

    private fun onStateFrame(obj: JSONObject) {
        val seq = obj.optLong("seq", lastSeq + 1)
        if (seq < lastSeq) return
        lastSeq = seq
        lastConfirmedAtMs = SystemClock.elapsedRealtime()

        val pos = obj.optLong("posMs", _state.value.confirmedMs)
        val dur = obj.optLong("durationMs", _state.value.durationMs)
        val framePlaying = obj.optBoolean("playing", _state.value.playing)
        val buffered = obj.optLong("bufferedMs", 0L)
        val phase = phaseOf(obj.optString("phase"))
        val volume = if (obj.has("volume")) obj.optDouble("volume", _state.value.volume.toDouble()).toFloat()
        else _state.value.volume

        val prev = _state.value
        val reconcileNow: Boolean
        val newTarget: Long
        val newPlaying: Boolean
        val newSyncing: Boolean

        when {
            prev.scrubbing -> {
                // Head leads; ghost chases. Keep the user's target. SYNCING reflects
                // staleness (a Wi-Fi hiccup: no fresh state within the grace window),
                // NOT how far the confirmed position trails the thumb — while dragging a
                // long film the ghost legitimately lags by seconds, and driving the
                // shimmer off that divergence would keep it lit for the whole gesture
                // (control-channel.md §4: healthy sync is invisible). We just stamped
                // lastConfirmedAtMs above, so a fresh frame reads as not-stale (false);
                // scrubTo raises it when frames actually dry up.
                newTarget = prev.targetMs
                newPlaying = prev.playing
                newSyncing = control.frameRhythm.syncing(SystemClock.elapsedRealtime(), lastConfirmedAtMs)
                reconcileNow = false
            }
            prev.skipping -> {
                // A tap run the user may still be adding to: the head is theirs, exactly as
                // under a drag. Ahead of `seekPending` deliberately — a second run can start
                // while an earlier seek is still outstanding, and that branch would adopt
                // `pos` and drag the bar off the position the thumb is building. SYNCING
                // reads staleness only (control-channel.md §4: healthy sync is invisible),
                // and lastConfirmedAtMs was just stamped, so a fresh frame reads not-stale.
                newTarget = prev.targetMs
                newPlaying = prev.playing
                newSyncing = control.frameRhythm.syncing(SystemClock.elapsedRealtime(), lastConfirmedAtMs)
                // A leading seek landing mid-run is settled here, because the TV plays on
                // from it: judged only after the window, its position could have drifted
                // past RECONCILE_MS and left the head waiting out SEEK_DEADLINE_MS. It is a
                // reconcile only while no later tap has moved the head off it.
                val landed = seekPending && skipRun.landedBy(pos)
                if (landed) seekPending = false
                reconcileNow = landed && prev.targetMs == skipRun.leadingTargetMs
            }
            seekPending -> {
                val outstandingMs = SystemClock.elapsedRealtime() - seekPendingSinceMs
                val outcome = SeekPolicy.pending(prev.targetMs, pos, phase, outstandingMs)
                if (outcome == SeekPolicy.Pending.WAITING) {
                    newTarget = prev.targetMs
                    newPlaying = prev.playing
                    newSyncing = true
                    reconcileNow = false
                } else {
                    // Arrived, or given up on: either way the TV's position is now the
                    // honest one. Only an arrival is a reconcile, so only it pulses.
                    seekPending = false
                    newTarget = pos
                    newPlaying = framePlaying
                    newSyncing = false
                    reconcileNow = outcome == SeekPolicy.Pending.ARRIVED
                }
            }
            else -> {
                // Idle: the head follows the TV so cross-surface commands mirror.
                newTarget = pos
                newSyncing = false
                reconcileNow = false
                if (playPending) {
                    val expired = SystemClock.elapsedRealtime() - playPendingSinceMs > PLAY_PENDING_MS
                    if (framePlaying == playCommanded || expired) {
                        // Our command took effect (or the window lapsed): adopt the
                        // authoritative value and stop suppressing. No haptic — the
                        // command already fired one at the tap.
                        playPending = false
                        newPlaying = framePlaying
                    } else {
                        // A stale in-flight frame still carries the pre-command value;
                        // hold the optimistic state and swallow its bogus transition.
                        newPlaying = prev.playing
                    }
                } else {
                    newPlaying = framePlaying
                    if (framePlaying != prev.playing) haptics.tryEmit(HapticCue.CONFIRM)
                }
            }
        }
        // The TV's phase follows its playWhenReady, never its hold while scrubbing, so a
        // frame under a drag still reports the viewer's choice — including a pause pressed
        // on the TV remote mid-drag, which the release marker must not undo.
        if (!playPending) {
            intendsPlaying = SeekPolicy.intendsPlayingAfter(phase, intendsPlaying)
        }

        _frames.value = _frames.value.next(pos, lastConfirmedAtMs)
        _state.value = prev.copy(
            confirmedMs = pos,
            durationMs = if (dur > 0L) dur else prev.durationMs,
            targetMs = newTarget,
            playing = newPlaying,
            bufferedMs = buffered,
            phase = phase,
            volume = volume,
            syncing = newSyncing,
        )
        if (reconcileNow) pulses.tryEmit(Unit)
    }

    private fun beginSeek(target: Long) {
        seekPending = true
        seekPendingSinceMs = SystemClock.elapsedRealtime()
        _state.update { it.copy(targetMs = target) }
        sendSeek(target)
    }

    /** Every `seek` this session sends goes through here. */
    private fun sendSeek(target: Long): Boolean {
        lastWireSeekAtMs = SystemClock.elapsedRealtime()
        return control.send(cmd("seek").put("posMs", target))
    }

    private fun cmd(t: String, overrideCastId: String? = castId): JSONObject =
        ControlProtocolV2.command(t, overrideCastId)

    private fun phaseOf(s: String?): PlaybackPhase = when (s) {
        "buffering" -> PlaybackPhase.BUFFERING
        "playing" -> PlaybackPhase.PLAYING
        "paused" -> PlaybackPhase.PAUSED
        "ended" -> PlaybackPhase.ENDED
        "error" -> PlaybackPhase.ERROR
        else -> PlaybackPhase.IDLE
    }

    private companion object {
        const val SEEK_THROTTLE_MS = 50L      // ≤ ~20 seeks/s (control-channel §4)
        const val PLAY_PENDING_MS = 600L      // hold optimistic play/pause past stale frames
        const val GENERIC_TITLE = "Video"
    }
}

/**
 * The position the last two accepted `state` frames reported and when each reached this
 * phone, on the monotonic clock. An [atMs] or [previousAtMs] of 0 means no such frame yet
 * in this cast.
 */
data class StateFrameStamp(
    val posMs: Long = 0L,
    val atMs: Long = 0L,
    val previousPosMs: Long = 0L,
    val previousAtMs: Long = 0L,
) {
    fun next(posMs: Long, atMs: Long): StateFrameStamp =
        StateFrameStamp(posMs = posMs, atMs = atMs, previousPosMs = this.posMs, previousAtMs = this.atMs)
}
