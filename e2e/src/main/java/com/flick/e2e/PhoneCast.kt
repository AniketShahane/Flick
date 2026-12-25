package com.flick.e2e

import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.max

private const val PHONE = "com.flick.sender"

// Copied from sender/src/main/res/values/strings.xml; the comment names each resource.
/** connect_heading ("Pick a TV\nto flick to.") */
private const val CONNECT_HEADING_START = "Pick a TV"
/** connect_nearby_label ("NEARBY · %1$d FOUND") */
private const val NEARBY_PREFIX = "NEARBY · "
/** nav_library */
private const val NAV_LIBRARY = "Library"
/** nav_devices */
private const val NAV_DEVICES = "Devices"
/** nav_remote */
private const val NAV_REMOTE = "Remote"
/** pair_code_heading ("Enter the code on %1$s") */
private const val CODE_HEADING_PREFIX = "Enter the code on "
/** pair_connect */
private const val PAIR_CONNECT = "Connect"
/** pair_confirm_wait */
private const val CONFIRM_ON_TV = "Look at your TV — confirm this phone there."
/** library_ready_pill ("Ready · %1$s") */
private const val READY_PILL_PREFIX = "Ready · "
/** library_offline_pill ("No Wi-Fi · %1$s") */
private const val OFFLINE_PILL_PREFIX = "No Wi-Fi · "
/** empty_no_tv */
private const val NO_TV_PILL = "Connect a TV to start casting"
/** a11y_open_connect */
private const val OPEN_CONNECT = "Connect to a TV"
/** library_loading */
private const val LIBRARY_LOADING = "READING YOUR LIBRARY…"
/** The library grid's testTag, exposed as a resource id (LibraryScreen sets testTagsAsResourceId). */
private const val LIBRARY_GRID = "library_grid"
/** a11y_back_to_library: the detail page's back disc. */
private const val BACK_TO_LIBRARY = "Back to your videos"
/** a11y_minimize_now_playing */
private const val MINIMIZE_NOW_PLAYING = "Back to your videos; casting continues"
/** a11y_restore_now_playing ("Open Now Playing controls for %1$s") */
private const val RESTORE_NOW_PLAYING_PREFIX = "Open Now Playing controls for "
/** a11y_cast_video ("Cast %1$s to %2$s"): the detail page's send control. */
private fun castPad(title: String) = "Cast $title to "
/** a11y_resume_video ("Resume %1$s from %2$s on %3$s") */
private fun resumePad(title: String) = "Resume $title from "
/** detail_resume_cta ("Resume from %1$s on %2$s"): the label of that control's click action. */
private val RESUME_CTA = Regex("""^Resume from (\S+) on .+$""")
/** a11y_stop_casting, also the visible np_stop */
private const val STOP_CASTING = "Stop casting"
/** a11y_seek_target: the scrub bar itself. */
private const val SEEK_BAR = "Seek target"
/** a11y_scrub_target ("Seek target: %1$s"): the position under the bar. */
private const val POSITION_PREFIX = "Seek target: "
/** a11y_np_remaining ("Time remaining: %1$s") */
private const val REMAINING_PREFIX = "Time remaining: "
/** syncing */
private const val SYNCING = "SYNCING…"
/** a11y_skip_forward */
private const val SKIP_FORWARD = "Skip forward 10 seconds"
/** a11y_pause */
private const val PAUSE_ON_TV = "Pause on TV"
/** a11y_play */
private const val PLAY_ON_TV = "Play on TV"
/** How long a press's effect is given to show before the control is pressed again. */
private const val PRESS_SETTLE_MS = 5_000L
/** How long a drop on the progress bar may stay hidden behind the remote's buffering face. */
private const val DROP_WAIT_MS = 30_000L
/** a11y_np_subs: the Subs segment. */
private const val SUBS_SEGMENT = "Subtitle tracks"
/** a11y_np_audio: the Audio segment. */
private const val AUDIO_SEGMENT = "Audio track and sync"
/** a11y_subs_attached: the Subs segment's state once a subtitle is on. */
private const val SUBS_ATTACHED_STATE = "Attached"
/** subs_title */
private const val SUBS_TITLE = "Subtitles"
/** subs_tab_file */
private const val SUBS_TAB_FILE = "File"
/** subs_pick_action */
private const val SUBS_PICK = "Choose a subtitle file"
/** a11y_subs_remove: present only while a subtitle is attached. */
private const val SUBS_REMOVE = "Remove the attached subtitle"
/** subs_done, and audio_delay_done on the Audio sheet */
private const val DONE = "Done"
/** subs_not_a_subtitle, subs_too_large, subs_unnamed_file, subs_size_unknown */
private val SUBS_REJECTIONS = listOf(
    "That isn't a subtitle file. Pick an .srt, .vtt, .ass or .ssa.",
    "That file is far too large to be a subtitle.",
    "Flick couldn't tell what that file is — the app it came from didn't give it a name Flick can read. Try picking it from this phone's own storage.",
    "The app that file came from won't say how big it is, and Flick only sends a subtitle it can measure. Save it to this phone, then pick it again.",
)
/** audio_track_section */
private const val AUDIO_TRACK_SECTION = "Track"
/** a11y_audio_track_selected */
private const val TRACK_SELECTED = "Selected"
/** audio_track_not_switched */
private const val TRACK_NOT_SWITCHED = "Your TV didn't switch the audio"

/** Every pair_error_* string: what the phone says when a pairing attempt ends badly. */
private val PAIR_ERRORS = mapOf(
    "pair_error_code" to "That code didn't match. Check the TV and try again.",
    "pair_error_unreachable" to "Nothing answered at that address. Check the TV is on with Flick open, and that the address matches the one on its pairing screen.",
    "pair_error_invalid" to "Enter the address, port and code exactly as they appear on your TV.",
    "pair_error_update" to "Update Flick on your TV, then try again.",
    "pair_error_qr" to "This QR code can't be used. Update Flick on both devices, then scan again.",
    "pair_error_pair_required" to "This TV needs pairing first. Scan its QR code, or enter the details shown on screen.",
    "pair_error_storage" to "Flick couldn't save this pairing. Check your phone's storage, then try again.",
    "pair_error_timeout" to "The TV didn't answer in time. Check its screen — the code has to be confirmed there.",
    "pair_error_refused" to "That TV answered straight away and nothing was listening at that port. Flick isn't open on it, or it couldn't open its port — check the TV's screen and the port shown there.",
    "pair_error_no_route" to "Your router refused to pass anything between this phone and that TV. Look for AP isolation, client isolation, or a guest network in its settings.",
    "pair_error_no_answer" to "This phone and that TV are on the same network, so the Wi-Fi isn't what's wrong. Check the TV is on with Flick open — if it is, your router may be set to keep devices apart.",
    "pair_error_no_network" to "This phone isn't on a Wi-Fi network, so nothing was sent. Join the Wi-Fi your TV is on, then try again.",
    "pair_error_address_unsupported" to "Flick only casts over private home networks, and that TV's address isn't one. Put both devices on your home Wi-Fi rather than a guest or work network — a normal home router hands out the right kind of address.",
    "pair_error_rejected" to "The TV refused the connection. Make sure its pairing screen is showing, then try again.",
    "pair_error_expired" to "That code expired — a new one is on the TV.",
    "pair_error_surface" to "The TV didn't accept this phone. Check its pairing screen, then try the code shown there.",
    "pair_error_locked" to "Too many attempts. Wait a moment, then use the new code on your TV.",
    "pair_error_tv_storage" to "The TV couldn't save this pairing. Restart Flick on the TV; another code won't help.",
    "pair_error_repair" to "Pairing couldn't be completed. Start again from the TV's pairing screen.",
    "pair_error_endpoint_changed" to "This TV's address just changed. Check it matches your TV, then enter the code again.",
)

private val DOCUMENTS_UI = setOf("com.google.android.documentsui", "com.android.documentsui")

private enum class Face(val report: String) {
    CONNECT("connect"),
    LIBRARY("library"),
    DETAIL("detail"),
    NOW_PLAYING("nowPlaying"),
}

/**
 * Runs on the phone emulator against the release build of the phone app, one phase per test
 * method. The app keeps running between phases; only this process restarts, so each phase
 * starts from whatever screen the previous one left.
 */
@RunWith(AndroidJUnit4::class)
class PhoneCast {

    @get:Rule
    val rules: TestRule = phaseRules()

    private val e2e = E2e(PHONE)

    @Test
    fun prepare() {
        e2e.launch(PHONE)
        val face = e2e.await("Opening Flick", 45_000L) { screen ->
            if (e2e.appInFront()) face(screen) else null
        }
        e2e.report("screen", face.report)
    }

    @Test
    fun pair() {
        val tvName = e2e.arg("flickTvName")
        val code = e2e.arg("flickCode")
        e2e.redact = { it.contains(code) }
        foreground()
        toConnect()

        val row = e2e.await("Finding \"$tvName\" in the NEARBY list", 90_000L) { screen ->
            phone(screen) { it.textValue.equals(tvName, ignoreCase = true) }?.clickable()
        }
        e2e.activate(row)
        e2e.await("Opening the code sheet for \"$tvName\"", 30_000L) { screen ->
            pairError(screen)?.let { e2e.fail("Opening the code sheet for \"$tvName\"", "the phone says \"$it\"") }
            phone(screen) { it.textValue.startsWith(CODE_HEADING_PREFIX) }
        }

        val field = e2e.await("Finding the code field", 10_000L) { screen ->
            phone(screen) { it.className?.toString() == "android.widget.EditText" }
        }
        field.performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT,
            Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, code) },
        )
        var connect = e2e.awaitOrNull(8_000L) { screen -> connectButton(screen)?.takeIf { it.isEnabled } }
        if (connect == null) {
            // The keyboard route, for a field that refused the accessibility text action.
            e2e.screen().let { screen -> phone(screen) { it.className?.toString() == "android.widget.EditText" } }
                ?.let(e2e::tap)
            e2e.pause(800L)
            e2e.device.executeShellCommand("input text $code")
            connect = e2e.await("Entering the four-digit code (Connect stays disabled)", 10_000L) { screen ->
                connectButton(screen)?.takeIf { it.isEnabled }
            }
        }
        e2e.activate(connect)

        // The TV can be answered within a poll, so the phone may go straight from sending to paired.
        val state = e2e.await("Sending the code to \"$tvName\"", 60_000L) { screen ->
            pairError(screen)?.let { e2e.fail("Pairing with \"$tvName\"", "the phone says \"$it\"") }
            when {
                phone(screen) { it.textValue == CONFIRM_ON_TV } != null -> "confirmOnTv"
                phone(screen) { it.textValue.startsWith(READY_PILL_PREFIX) } != null -> "paired"
                else -> null
            }
        }
        e2e.report("pairState", state)
    }

    @Test
    fun awaitPaired() {
        val tvName = e2e.optionalArg("flickTvName")
        foreground()
        val pill = e2e.await("Waiting for the phone to finish pairing", 90_000L) { screen ->
            pairError(screen)?.let { e2e.fail("Finishing the pairing", "the phone says \"$it\"") }
            phone(screen) { node ->
                node.textValue.startsWith(READY_PILL_PREFIX) &&
                    (tvName == null || node.textValue.removePrefix(READY_PILL_PREFIX).equals(tvName, ignoreCase = true))
            }
        }
        e2e.report("pairedTv", pill.textValue.removePrefix(READY_PILL_PREFIX))
        toLibrary()
        e2e.report("screen", Face.LIBRARY.report)
    }

    @Test
    fun cast() {
        val title = e2e.arg("flickFilmTitle")
        foreground()
        openFilm(title)
        val pad = e2e.await("Waiting for the send control on \"$title\" to be ready", 30_000L) { screen ->
            pad(screen, title)?.takeIf { it.isEnabled && it.hasAction(AccessibilityNodeInfo.ACTION_CLICK) }
        }
        e2e.report("padAction", if (pad.descValue.startsWith("Resume")) "resume" else "cast")
        send(pad, title)
        awaitNowPlaying("Casting \"$title\"")
        val position = awaitPlaying("Waiting for \"$title\" to start playing")
        e2e.report("positionMs", position.toString())
        duration(e2e.screen())?.let { e2e.report("durationMs", it.toString()) }
    }

    @Test
    fun seek() {
        val fraction = e2e.arg("flickSeekFraction").toFloatOrNull()?.takeIf { it in 0.02f..0.98f }
            ?: throw StepFailure("flickSeekFraction must be a number between 0.02 and 0.98.")
        ensureNowPlaying()
        val durationMs = e2e.await("Reading the film's length off the remote", 20_000L) { duration(it)?.takeIf { d -> d > 0 } }
        val targetMs = (fraction * durationMs).toLong()
        e2e.report("targetMs", targetMs.toString())

        fun near(p: Long, releasedAt: Long) =
            p >= targetMs - 3_000L && p <= targetMs + max(8_000L, durationMs / 20) + (SystemClock.elapsedRealtime() - releasedAt)

        // A drag that begins while the TV refills its buffer lands on the remote's buffering face
        // (the bar is not on screen then), so a drag whose drop the remote does not show is made
        // again, from a freshly found bar. After a drop that did land, the TV fetches the new spot
        // and the remote may show only its buffering face for a while, so that alone is waited out.
        var drags = 0
        var releasedAt = 0L
        while (true) {
            drags++
            val bar = e2e.await("Finding the progress bar", 45_000L) { screen ->
                phone(screen) { it.descValue == SEEK_BAR }
            }
            if (!fullyOnScreen(bar)) {
                bar.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id)
                e2e.pause(1_000L)
            }
            val fresh = e2e.awaitOrNull(10_000L) { screen ->
                phone(screen) { it.descValue == SEEK_BAR }?.takeIf(::fullyOnScreen)
            }
            if (fresh == null) {
                if (drags >= 6) e2e.fail("Bringing the progress bar on screen", "it was not fully on screen after $drags tries")
                continue
            }
            val current = fresh.rangeInfo?.current ?: (position(e2e.screen())?.toFloat()?.div(durationMs) ?: 0f)
            // Pressed away from the thumb, the bar maps the finger absolutely (x / width), so the
            // drag ends exactly on the target. Pressed on the thumb it would map relative to the
            // grab (ScrubGrab), and the end point would depend on where the thumb sat.
            val start = listOf(0.08f, 0.92f, 0.3f, 0.7f, 0.5f)
                .firstOrNull { abs(it - current) > 0.15f && abs(it - fraction) > 0.15f } ?: 0.5f
            val r = fresh.bounds
            val y = r.centerY()
            fun x(f: Float) = (r.left + f * r.width()).toInt().coerceIn(r.left + 1, r.right - 1)
            if (!e2e.device.swipe(x(start), y, x(fraction), y, 60)) {
                e2e.fail("Dragging the progress bar to ${(fraction * 100).toInt()} %", "the gesture was not injected")
            }
            releasedAt = SystemClock.elapsedRealtime()
            val landed = e2e.awaitOrNull(DROP_WAIT_MS) { screen ->
                val p = position(screen) ?: return@awaitOrNull null
                when {
                    near(p, releasedAt) -> true
                    SystemClock.elapsedRealtime() - releasedAt >= PRESS_SETTLE_MS -> false
                    else -> null
                }
            }
            if (landed == true) break
            if (drags >= 6) {
                e2e.fail(
                    "Dragging the progress bar to ${(fraction * 100).toInt()} %",
                    "the remote never showed the drop near ${targetMs / 1000} s after $drags drags",
                )
            }
        }
        e2e.report("drags", drags.toString())

        var last: Long? = null
        val settled = e2e.await("Waiting for the playhead to settle near ${targetMs / 1000} s", 60_000L, 1_000L) { screen ->
            if (phone(screen) { it.textValue == SYNCING } != null) return@await null
            val p = position(screen) ?: return@await null
            val moving = last?.let { p > it } == true
            last = p
            p.takeIf { near(it, releasedAt) && moving }
        }
        e2e.report("positionMs", settled.toString())
    }

    @Test
    fun skip() {
        ensureNowPlaying()
        // Run while paused (the pause phase), so the two skips are all that moves the playhead.
        var last: Long? = null
        val before = e2e.await("Reading the paused playhead", 30_000L, 1_500L) { screen ->
            val p = position(screen) ?: return@await null
            p.takeIf { it == last }.also { last = p }
        }
        e2e.report("positionBeforeMs", before.toString())
        val presses = (1..2).map { n ->
            pressUntil("Skipping forward 10 s ($n of 2)", 45_000L, { screen -> phone(screen) { it.descValue == SKIP_FORWARD } }) { screen ->
                (position(screen) ?: 0L) >= before + n * 10_000L - 1_000L
            }
        }
        e2e.report("skipPresses", presses.joinToString("+"))
        val after = e2e.await("Waiting for the playhead to land 20 s on", 45_000L, 1_000L) { screen ->
            if (phone(screen) { it.textValue == SYNCING } != null) return@await null
            position(screen)?.takeIf { it >= before + 19_000L }
        }
        e2e.report("positionAfterMs", after.toString())
        e2e.report("positionMs", after.toString())
    }

    @Test
    fun pause() = transport(PAUSE_ON_TV, PLAY_ON_TV)

    @Test
    fun play() = transport(PLAY_ON_TV, PAUSE_ON_TV)

    private fun transport(press: String, then: String) {
        ensureNowPlaying()
        val presses = pressUntil("Pressing \"$press\" until the remote offers \"$then\"", 60_000L, { screen ->
            phone(screen) { it.descValue == press }
        }) { screen -> phone(screen) { it.descValue == then } != null }
        e2e.report("presses", presses.toString())
    }

    /**
     * Presses [control] until [landed] holds, and returns how many presses that took.
     *
     * While the TV refills its buffer the remote swaps its whole transport for a buffering face
     * (NowPlayingScreen's showBuffering), and back when it is full again. A control read from
     * one snapshot can be gone by the time it is pressed: the accessibility click then does
     * nothing, and a tap at its old place would land on the buffering face. So nothing is
     * tapped, and the press is repeated until its effect shows. An accessibility click that a
     * busy UI thread answers late still lands, so each press's effect is awaited before another.
     */
    private fun pressUntil(
        step: String,
        timeoutMs: Long,
        control: (Screen) -> AccessibilityNodeInfo?,
        landed: (Screen) -> Boolean,
    ): Int {
        var presses = 0
        e2e.await(step, timeoutMs) { screen ->
            if (landed(screen)) return@await true
            val node = control(screen)?.clickable() ?: return@await null
            if (runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)) presses++
            e2e.awaitOrNull(PRESS_SETTLE_MS) { later -> true.takeIf { landed(later) } }
        }
        return presses
    }

    @Test
    fun subtitles() {
        val file = e2e.arg("flickSubtitleFile")
        ensureNowPlaying()
        pressUntil("Opening the Subtitles sheet", 60_000L, { screen -> phone(screen) { it.descValue == SUBS_SEGMENT } }) { screen ->
            phone(screen) { it.textValue == SUBS_TITLE } != null
        }
        val fileTab = e2e.await("Finding the File tab", 10_000L) { screen -> phone(screen) { it.descValue == SUBS_TAB_FILE } }
        if (!fileTab.isSelected) e2e.activate(fileTab)
        e2e.activate(
            e2e.await("Finding \"$SUBS_PICK\"", 10_000L) { screen -> phone(screen) { it.textValue == SUBS_PICK } },
        )

        pickInDocumentsUi(file)

        e2e.await("Waiting for Flick to show $file attached", 45_000L) { screen ->
            SUBS_REJECTIONS.firstOrNull { text -> phone(screen) { it.textValue == text } != null }
                ?.let { e2e.fail("Attaching $file", "Flick refused it: \"$it\"") }
            true.takeIf {
                e2e.appInFront() &&
                    (phone(screen) { it.textValue == file } != null || phone(screen) { it.descValue == SUBS_REMOVE } != null)
            }
        }
        closeSheet(SUBS_TITLE)
        val state = e2e.awaitOrNull(10_000L) { screen ->
            phone(screen) { it.descValue == SUBS_SEGMENT && it.stateValue == SUBS_ATTACHED_STATE }
        }
        e2e.report("subtitle", file)
        e2e.report("subsSegmentState", if (state != null) "attached" else "not shown")
    }

    @Test
    fun audio() {
        ensureNowPlaying()
        pressUntil("Opening the Audio sheet", 60_000L, { screen -> phone(screen) { it.descValue == AUDIO_SEGMENT } }) { screen ->
            phone(screen) { it.textValue == AUDIO_TRACK_SECTION } != null
        }
        val rows = e2e.await("Waiting for the Audio sheet to list two tracks", 60_000L) { screen ->
            if (phone(screen) { it.textValue == AUDIO_TRACK_SECTION } == null) return@await null
            trackRows(screen).takeIf { it.size >= 2 }
        }
        val target = rows.firstOrNull { !it.trackSelected() && it.isEnabled }
            ?: e2e.fail("Choosing the other audio track", "no listed track is both playable and unselected")
        val wanted = target.descValue
        e2e.activate(target)
        e2e.await("Waiting for the TV to switch to \"$wanted\"", 45_000L) { screen ->
            if (phone(screen) { it.textValue == TRACK_NOT_SWITCHED } != null) {
                e2e.fail("Switching the audio to \"$wanted\"", "the phone says \"$TRACK_NOT_SWITCHED\"")
            }
            trackRows(screen).firstOrNull { it.descValue == wanted && it.trackSelected() }
        }
        e2e.report("audioTrack", wanted.substringBefore(", "))
        e2e.report("audioTrackDescription", wanted)
        closeSheet(AUDIO_TRACK_SECTION)
    }

    @Test
    fun stop() {
        val title = e2e.arg("flickFilmTitle")
        ensureNowPlaying()
        leaveWithStop()
        openFilm(title)
        val pad = e2e.awaitOrNull(45_000L) { screen ->
            pad(screen, title)?.takeIf { it.descValue.startsWith(resumePad(title)) }
        } ?: run {
            val shown = pad(e2e.screen(), title)?.descValue ?: "no send control"
            e2e.fail(
                "Reading the resume offer for \"$title\"",
                "the detail page offers no resume (its send control says \"$shown\"); Flick offers one only " +
                    "from 10 s in to before the last 30 s or 5 % of the film",
            )
        }
        val cta = pad.clickLabel()?.takeIf { RESUME_CTA.matches(it) }
        val time = cta?.let { RESUME_CTA.matchEntire(it)?.groupValues?.get(1) }
            ?: pad.descValue.removePrefix(resumePad(title)).substringBefore(" on ")
        val resumeMs = parseTimecode(time)
            ?: e2e.fail("Reading the resume offer for \"$title\"", "\"$time\" is not a time")
        e2e.report("resumeText", cta ?: pad.descValue)
        e2e.report("resumeMs", resumeMs.toString())
    }

    @Test
    fun resume() {
        val title = e2e.arg("flickFilmTitle")
        foreground()
        if (pad(e2e.screen(), title) == null) openFilm(title)
        val pad = e2e.await("Waiting for the resume control on \"$title\"", 30_000L) { screen ->
            pad(screen, title)?.takeIf {
                it.descValue.startsWith(resumePad(title)) && it.isEnabled && it.hasAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
        }
        send(pad, title)
        awaitNowPlaying("Resuming \"$title\"")
        val position = awaitPlaying("Waiting for \"$title\" to play again")
        e2e.report("positionMs", position.toString())
    }

    @Test
    fun stopFinal() {
        ensureNowPlaying()
        leaveWithStop()
        val face = e2e.await("Reading the screen after \"$STOP_CASTING\"", 10_000L) { screen ->
            face(screen)?.takeIf { it != Face.NOW_PLAYING }
        }
        e2e.report("screen", face.report)
    }

    // The buffering face hides Stop as well, so this waits it out the way the transport does.
    private fun leaveWithStop() {
        pressUntil("Leaving Now Playing with \"$STOP_CASTING\"", 75_000L, { screen ->
            phone(screen) { it.descValue == STOP_CASTING }
        }) { screen -> face(screen).let { it != null && it != Face.NOW_PLAYING } }
    }

    // --- navigation ---------------------------------------------------------------------

    private fun phone(screen: Screen, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? =
        screen.find { it.pkg == PHONE && it.isVisibleToUser && predicate(it) }

    // While the TV refills its buffer the remote swaps its controls, Stop included, for a
    // buffering panel; the minimise control stays.
    private fun face(screen: Screen): Face? = when {
        phone(screen) { it.descValue == STOP_CASTING || it.descValue == MINIMIZE_NOW_PLAYING } != null -> Face.NOW_PLAYING
        phone(screen) { it.descValue == BACK_TO_LIBRARY } != null -> Face.DETAIL
        phone(screen) { it.textValue.startsWith(CONNECT_HEADING_START) || it.textValue.startsWith(NEARBY_PREFIX) } != null ->
            Face.CONNECT
        phone(screen) { node ->
            node.viewIdResourceName == LIBRARY_GRID || node.textValue == LIBRARY_LOADING ||
                node.textValue.startsWith(READY_PILL_PREFIX) || node.textValue.startsWith(OFFLINE_PILL_PREFIX) ||
                node.textValue == NO_TV_PILL || node.descValue == OPEN_CONNECT
        } != null -> Face.LIBRARY
        else -> null
    }

    private fun foreground() {
        if (!e2e.appInFront()) e2e.launch(PHONE)
        e2e.await("Bringing Flick to the front", 30_000L) { screen ->
            true.takeIf { e2e.appInFront() && face(screen) != null }
        }
    }

    /** A nav tab merges its label into the clickable tab, so the label is the tab's own text. */
    private fun navTab(screen: Screen, label: String): AccessibilityNodeInfo? =
        phone(screen) { it.textValue == label && (it.isClickable || it.hasAction(AccessibilityNodeInfo.ACTION_CLICK)) }

    private fun toConnect() {
        var lastPress = 0L
        e2e.await("Opening the Devices screen", 30_000L) { screen ->
            when (face(screen)) {
                Face.CONNECT -> return@await true
                Face.DETAIL -> throttled(lastPress) { phone(screen) { it.descValue == BACK_TO_LIBRARY }?.let(e2e::activate) }
                Face.NOW_PLAYING -> throttled(lastPress) { phone(screen) { it.descValue == MINIMIZE_NOW_PLAYING }?.let(e2e::activate) }
                else -> throttled(lastPress) { navTab(screen, NAV_DEVICES)?.let(e2e::activate) }
            }?.let { lastPress = it }
            null
        }
    }

    private fun toLibrary() {
        var lastPress = 0L
        e2e.await("Opening the Library", 30_000L) { screen ->
            when (face(screen)) {
                Face.LIBRARY -> return@await true.takeIf { phone(screen) { it.textValue == LIBRARY_LOADING } == null }
                Face.DETAIL -> throttled(lastPress) { phone(screen) { it.descValue == BACK_TO_LIBRARY }?.let(e2e::activate) }
                Face.NOW_PLAYING -> throttled(lastPress) { phone(screen) { it.descValue == MINIMIZE_NOW_PLAYING }?.let(e2e::activate) }
                else -> throttled(lastPress) { navTab(screen, NAV_LIBRARY)?.let(e2e::activate) }
            }?.let { lastPress = it }
            null
        }
    }

    /** Presses at most once every three seconds, so a slow route change is not pressed twice. */
    private inline fun throttled(lastPress: Long, press: () -> Unit?): Long? {
        val now = SystemClock.elapsedRealtime()
        if (now - lastPress < 3_000L) return null
        return press()?.let { now }
    }

    private fun openFilm(title: String) {
        toLibrary()
        val tile = e2e.await("Finding \"$title\" in the library", 45_000L) { screen ->
            val found = phone(screen) { it.textValue == title }?.clickable()
            if (found == null) {
                screen.find { it.viewIdResourceName == LIBRARY_GRID }
                    ?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            }
            found
        }
        e2e.activate(tile)
        e2e.await("Opening the detail page of \"$title\"", 30_000L) { screen -> pad(screen, title) }
    }

    /**
     * The detail page's send control. FlickPad clears its children's semantics and speaks as
     * one button: a description naming the film and the TV, and a click whose label is the
     * call to action (detail_cta / detail_resume_cta).
     */
    private fun pad(screen: Screen, title: String): AccessibilityNodeInfo? = phone(screen) {
        it.descValue.startsWith(castPad(title)) || it.descValue.startsWith(resumePad(title))
    }

    /** A drag on the poster is the sighted send; the control's own click is the reader's. */
    private fun send(pad: AccessibilityNodeInfo, title: String) {
        if (!pad.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            e2e.fail("Sending \"$title\" to the TV", "the send control refused its click action")
        }
    }

    private fun awaitNowPlaying(step: String) {
        e2e.await("$step (waiting for Now Playing)", 90_000L) { screen ->
            pairError(screen)?.let { e2e.fail(step, "the phone says \"$it\"") }
            true.takeIf { face(screen) == Face.NOW_PLAYING }
        }
    }

    private fun ensureNowPlaying() {
        foreground()
        var lastPress = 0L
        e2e.await("Opening Now Playing", 30_000L) { screen ->
            if (face(screen) == Face.NOW_PLAYING) return@await true
            throttled(lastPress) {
                (phone(screen) { it.descValue.startsWith(RESTORE_NOW_PLAYING_PREFIX) } ?: navTab(screen, NAV_REMOTE))
                    ?.let(e2e::activate)
            }?.let { lastPress = it }
            null
        }
    }

    // --- reading the remote ---------------------------------------------------------------

    private fun position(screen: Screen): Long? =
        phone(screen) { it.descValue.startsWith(POSITION_PREFIX) }
            ?.let { parseTimecode(it.descValue.removePrefix(POSITION_PREFIX)) }

    private fun duration(screen: Screen): Long? {
        val p = position(screen) ?: return null
        val left = phone(screen) { it.descValue.startsWith(REMAINING_PREFIX) }
            ?.let { parseTimecode(it.descValue.removePrefix(REMAINING_PREFIX)) } ?: return null
        return p + left
    }

    /** The playhead, once two reads at least two seconds apart show it moving forward. */
    private fun awaitPlaying(step: String): Long {
        var first: Pair<Long, Long>? = null
        return e2e.await(step, 60_000L, 1_000L) { screen ->
            val p = position(screen) ?: return@await null
            val now = SystemClock.elapsedRealtime()
            val seen = first
            if (seen == null || p < seen.first) {
                first = p to now
                null
            } else {
                p.takeIf { it >= seen.first + 2_000L && now - seen.second >= 2_000L }
            }
        }
    }

    private fun fullyOnScreen(node: AccessibilityNodeInfo): Boolean {
        val r = node.bounds
        return node.isVisibleToUser && r.width() > 0 && r.top >= 0 && r.bottom <= e2e.device.displayHeight
    }

    /** The label may be a child of the button, so the enabled flag is read on the clickable. */
    private fun connectButton(screen: Screen): AccessibilityNodeInfo? =
        phone(screen) { it.textValue == PAIR_CONNECT }?.clickable()

    private fun pairError(screen: Screen): String? =
        PAIR_ERRORS.values.firstOrNull { text -> phone(screen) { it.textValue == text } != null }

    /** AudioTrackRow is a selectable with Role.RadioButton, which Compose reports as this class. */
    private fun trackRows(screen: Screen): List<AccessibilityNodeInfo> = screen.all {
        it.pkg == PHONE && it.isVisibleToUser && it.className?.toString() == "android.widget.RadioButton"
    }

    @Suppress("DEPRECATION") // isChecked: the boolean form is the one every API level answers.
    private fun AccessibilityNodeInfo.trackSelected(): Boolean = stateValue == TRACK_SELECTED || isChecked || isSelected

    private fun closeSheet(marker: String) {
        e2e.activate(e2e.await("Finding \"$DONE\"", 10_000L) { screen -> phone(screen) { it.textValue == DONE } })
        e2e.await("Closing the sheet", 20_000L) { screen ->
            true.takeIf { phone(screen) { it.textValue == marker } == null }
        }
    }

    // --- the system file picker -----------------------------------------------------------

    /**
     * DocumentsUI opens wherever it was last left, Recent on a fresh image. The file is looked
     * for where it is, then under Downloads from the roots drawer, then by search, then by
     * walking internal storage to its Download folder. Its rows react to real touches.
     */
    private fun pickInDocumentsUi(file: String) {
        e2e.await("Opening the system file picker", 30_000L) { screen ->
            true.takeIf { screen.has { it.pkg in DOCUMENTS_UI } }
        }
        val strategies: List<Pair<String, () -> Unit>> = listOf(
            "where the picker opened" to {},
            "under Downloads" to { openRoot { it.equals("Downloads", ignoreCase = true) } },
            "by searching for it" to { searchFor(file) },
            "in internal storage's Download folder" to {
                openRoot { name ->
                    name.contains("storage", ignoreCase = true) || name.startsWith("sdk_", ignoreCase = true) ||
                        name.contains("Pixel", ignoreCase = true)
                }
                e2e.awaitOrNull(8_000L) { screen -> docs(screen) { it.textValue == "Download" } }?.let(e2e::tap)
            },
        )
        val tried = mutableListOf<String>()
        for ((where, reach) in strategies) {
            if (!e2e.screen().has { it.pkg in DOCUMENTS_UI }) break
            runCatching(reach)
            tried += where
            val row = e2e.awaitOrNull(10_000L, 700L) { screen ->
                val hit = docs(screen) { it.textValue == file }
                if (hit == null) {
                    screen.find { it.pkg in DOCUMENTS_UI && it.viewIdResourceName?.endsWith(":id/dir_list") == true }
                        ?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                }
                hit
            } ?: continue
            e2e.tap(row)
            val back = e2e.awaitOrNull(15_000L) { screen ->
                true.takeIf { !screen.has { it.pkg in DOCUMENTS_UI } && e2e.appInFront() }
            }
            if (back != null) return
        }
        if (!e2e.screen().has { it.pkg in DOCUMENTS_UI }) return
        e2e.fail("Picking $file in the system file picker", "it was not found (looked ${tried.joinToString(", ")})")
    }

    private fun docs(screen: Screen, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? =
        screen.find { it.pkg in DOCUMENTS_UI && it.isVisibleToUser && predicate(it) }

    private fun openRoot(matches: (String) -> Boolean) {
        val drawer = e2e.awaitOrNull(5_000L) { screen -> docs(screen) { it.descValue == "Show roots" } }
        drawer?.let(e2e::tap)
        // The toolbar can carry the same word as a root's row; only the row is clickable.
        val root = e2e.awaitOrNull(8_000L) { screen ->
            screen.all { it.pkg in DOCUMENTS_UI && it.isVisibleToUser && it.textValue.isNotEmpty() && matches(it.textValue) }
                .firstNotNullOfOrNull { it.clickable() }
        } ?: return
        e2e.tap(root)
    }

    private fun searchFor(file: String) {
        val search = e2e.awaitOrNull(5_000L) { screen ->
            docs(screen) { it.descValue == "Search" || it.viewIdResourceName?.endsWith(":id/option_menu_search") == true }
        } ?: return
        e2e.tap(search)
        val box = e2e.awaitOrNull(5_000L) { screen -> docs(screen) { it.className?.toString() == "android.widget.EditText" } }
            ?: return
        box.performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT,
            Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, file) },
        )
        e2e.device.pressEnter()
    }
}
