package com.flick.receiver.player

import android.graphics.ImageFormat
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.flick.receiver.net.ExternalSubtitle
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The TV's subtitle behaviour through the real [PlayerController] and Media3 — track
 * selection, lazy loading and the reload deadline are only real on a device. A loopback
 * server stands in for the phone and serves the films by byte range, as the phone does.
 *
 * The films are 60 s of flat colour and silence (H.264 + AAC), made with ffmpeg 6.1 from
 * `color` and `anullsrc` sources, and every text track has a one-second cue each second. A
 * subtitle loads only once selected, and Media3 discards its cues that start before the
 * position its load began at, so a single long cue would vanish whenever the load starts
 * after it; with a cue each second the next one shows while the film plays. Every track
 * says something different, so the drawn cue names the track that drew it:
 * - `film-default.mkv`: an embedded SubRip track flagged default, the common MKV case
 * - `film-forced.mkv`: the same track flagged default and forced
 * - `film-plain.mp4`: no text track, like most phone recordings
 * - `film-timedtext.mp4`: an embedded tx3g track
 * - `attached-a.srt`: CRLF SubRip with non-ASCII text, as the phone serves a download
 * - `attached-b.vtt`: WebVTT, as a file picked on the phone may be
 */
@RunWith(AndroidJUnit4::class)
class SubtitlePlaybackDeviceTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private lateinit var server: LoopbackFileServer
    private lateinit var controller: PlayerController
    private lateinit var frames: ImageReader
    private lateinit var frameThread: HandlerThread
    private val failures = mutableListOf<String>()
    private val dropped = mutableListOf<String>()
    private var unplayableVideo = false
    private var firstFrames = 0

    @Before
    fun startPhoneAndTv() {
        val assets = instrumentation.context.assets
        val routes = HashMap<String, ByteArray>()
        for (name in FILMS + SUBTITLES) {
            routes[pathOf(name)] = assets.open("subtitles/$name").use { it.readBytes() }
        }
        server = LoopbackFileServer(routes)
        frameThread = HandlerThread("frames").apply { start() }
        // The decoder needs somewhere to put frames for the reload watchdog to see any.
        frames = ImageReader.newInstance(320, 180, ImageFormat.PRIVATE, 4).apply {
            setOnImageAvailableListener({ reader -> reader.acquireLatestImage()?.close() }, Handler(frameThread.looper))
        }
        onMain {
            controller = PlayerController(instrumentation.targetContext)
            controller.setPlaybackFailureListener { error, _ -> recordFailure("playback", error) }
            controller.setExternalSubtitleDroppedListener { _, subtitle -> dropped += subtitle.label }
        }
    }

    @After
    fun stopPhoneAndTv() {
        onMain { controller.release() }
        frames.close()
        frameThread.quitSafely()
        server.close()
    }

    @Test
    fun theFilmsOwnDefaultTrackStillShowsWithNothingAttached() {
        startFilm("film-default.mkv", subtitle = null)
        showAt(5_000, FILM_LINE)
        val tracks = onMain { controller.subtitleTracks() }
        assertEquals(1, tracks.size)
        assertTrue(tracks.single().isSelected)
        assertNoFailure()
    }

    @Test
    fun anAttachedSubtitleShowsOverTheFilmsDefaultTrack() {
        startFilm("film-default.mkv", ATTACHED_A)
        showAt(5_000, A_LINE)
        assertOnlyAttachedSelected(expectedTracks = 2)
        assertNoFailure()
    }

    @Test
    fun anAttachedSubtitleShowsOverAForcedTrack() {
        startFilm("film-forced.mkv", ATTACHED_A)
        showAt(5_000, A_LINE)
        assertOnlyAttachedSelected(expectedTracks = 2)
        assertNoFailure()
    }

    @Test
    fun anAttachedSubtitleShowsOnAFilmWithNoTextTrack() {
        startFilm("film-plain.mp4", ATTACHED_B)
        showAt(5_000, B_LINE)
        assertOnlyAttachedSelected(expectedTracks = 1)
        assertNoFailure()
    }

    @Test
    fun anAttachedSubtitleShowsBesideAnMp4TextTrack() {
        startFilm("film-timedtext.mp4", ATTACHED_A)
        showAt(5_000, A_LINE)
        assertOnlyAttachedSelected(expectedTracks = 2)
        assertNoFailure()
    }

    /** The cast Aniket reported: a subtitle downloaded mid-film onto an MKV with its own track. */
    @Test
    fun attachingMidFilmShowsTheSubtitleAndKeepsItPastTheReloadDeadline() {
        startFilm("film-default.mkv", subtitle = null)
        showAt(5_000, FILM_LINE)
        reload("film-default.mkv", ATTACHED_A)
        showAt(6_000, A_LINE)
        outlastReloadDeadline()
        showAt(7_000, A_LINE)
        assertOnlyAttachedSelected(expectedTracks = 2)
        assertNoFailure()
    }

    @Test
    fun swappingToAnotherSubtitleShowsTheNewOne() {
        startFilm("film-plain.mp4", ATTACHED_A)
        showAt(5_000, A_LINE)
        reload("film-plain.mp4", ATTACHED_B)
        showAt(6_000, B_LINE)
        outlastReloadDeadline()
        showAt(7_000, B_LINE)
        assertOnlyAttachedSelected(expectedTracks = 1)
        assertNoFailure()
    }

    @Test
    fun offStaysOffAndEitherTrackCanBePickedBack() {
        startFilm("film-default.mkv", ATTACHED_A)
        showAt(5_000, A_LINE)

        onMain { controller.selectSubtitleTrack(null) }
        showAt(6_000, NO_LINE)
        assertTrue(onMain { controller.subtitleTracks() }.none { it.isSelected })
        // The attached track must not come back on its own once the viewer has chosen.
        showAt(9_000, NO_LINE)
        assertTrue(onMain { controller.subtitleTracks() }.none { it.isSelected })

        val filmTrack = onMain { controller.subtitleTracks() }.single { it.label != ATTACHED_A.label }
        onMain { controller.selectSubtitleTrack(filmTrack.id) }
        showAt(10_000, FILM_LINE)
        showAt(11_000, FILM_LINE)

        val attached = onMain { controller.subtitleTracks() }.single { it.label == ATTACHED_A.label }
        onMain { controller.selectSubtitleTrack(attached.id) }
        showAt(12_000, A_LINE)
        assertNoFailure()
    }

    @Test
    fun aSubtitleThatCannotBeFetchedNeverStopsTheFilm() {
        val missing = ExternalSubtitle(url = server.origin + pathOf("missing.srt"), label = "missing.srt", language = "en")
        startFilm("film-plain.mp4", missing)
        waitFor("the missing subtitle to be asked for") { server.requests.contains(pathOf("missing.srt")) }
        onMain { controller.seekTo(5_000) }
        SystemClock.sleep(3_000)
        assertEquals(Player.STATE_READY, onMain { controller.player?.playbackState })
        assertNull(onMain { controller.player?.playerError })
        assertNoFailure()
    }

    // --- Driving the TV ----------------------------------------------------------------------

    private fun startFilm(film: String, subtitle: ExternalSubtitle?) {
        onMain {
            controller.playStartup(
                url = server.origin + pathOf(film),
                startMs = 0L,
                mediaId = MEDIA_ID,
                subtitle = subtitle,
                onFirstFrame = { firstFrames++ },
                onError = { error, _ -> recordFailure("startup", error) },
                onRotationRePrepare = {},
            )
            controller.player!!.setVideoSurface(frames.surface)
        }
        waitFor("the film to be ready") { controller.player?.playbackState == Player.STATE_READY }
        // The stage raises the picture once its card is down; here nothing else will.
        onMain { controller.onPictureUp() }
    }

    private fun reload(film: String, subtitle: ExternalSubtitle) {
        val reloaded = onMain {
            controller.reloadInPlace(server.origin + pathOf(film), controller.player!!.currentPosition, MEDIA_ID, subtitle)
        }
        assertTrue("reloadInPlace refused", reloaded)
    }

    /** Seeks the way the phone's bar does and waits, while the film plays, for exactly [line]. */
    private fun showAt(positionMs: Long, line: String) {
        onMain { controller.seekTo(positionMs) }
        waitFor("\"$line\" on screen at ${positionMs}ms") {
            val player = controller.player
            player != null && player.playbackState == Player.STATE_READY && cueText() == line
        }
        // A cue that flips back a moment later is the regression this guards.
        SystemClock.sleep(SETTLE_MS)
        assertEquals("the line on screen ${SETTLE_MS}ms later. ${describe()}", line, onMain { cueText() })
    }

    private fun outlastReloadDeadline() {
        SystemClock.sleep(PlayerController.SUBTITLE_RELOAD_DEADLINE_MS + 2_000L)
        assertFalse("subtitle dropped. ${describe()}", onMain { controller.subtitleDropped })
        assertTrue("subtitle dropped: $dropped", dropped.isEmpty())
    }

    private fun assertOnlyAttachedSelected(expectedTracks: Int) {
        val tracks = onMain { controller.subtitleTracks() }
        assertEquals(describe(), expectedTracks, tracks.size)
        val external = onMain { externalSubtitleTrack(controller.player!!.currentTracks) }
        assertTrue("attached track not selected. ${describe()}", external?.selected == true)
        assertEquals(describe(), 1, tracks.count { it.isSelected })
        assertFalse(onMain { controller.subtitleDropped })
        assertTrue("subtitle dropped: $dropped", dropped.isEmpty())
    }

    private fun assertNoFailure() {
        Log.i(TAG, "done: firstFrames=$firstFrames unplayableVideo=$unplayableVideo ${describe()}")
        assertTrue("failures: $failures", failures.isEmpty())
    }

    /**
     * Emulators may have no hardware H.264 decoder, and this app plays video on hardware
     * only, so a missing picture is reported rather than failed: subtitles do not need one.
     */
    private fun recordFailure(where: String, error: PlaybackException) {
        if (error.cause is UnplayableVideoTrackException) {
            unplayableVideo = true
            Log.w(TAG, "no hardware video decoder on this device; subtitles are judged without a picture")
            return
        }
        failures += "$where: ${error.errorCodeName} ${error.cause}"
    }

    private fun cueText(): String =
        controller.player?.currentCues?.cues.orEmpty().joinToString(" | ") { it.text?.toString().orEmpty() }

    private fun describe(): String = onMain {
        val player = controller.player
        "state=${player?.playbackState} positionMs=${player?.currentPosition} cues=\"${cueText()}\" " +
            "tracks=${controller.subtitleTracks().map { "${it.id}:${it.label}:${it.mimeType}:${if (it.isSelected) "on" else "off"}" }} " +
            "dropped=${controller.subtitleDropped} requests=${server.requests.map { it.substringAfterLast('/').take(6) }}"
    }

    private fun waitFor(what: String, timeoutMs: Long = WAIT_MS, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (onMain(condition)) return
            SystemClock.sleep(50)
        }
        fail("Timed out after ${timeoutMs}ms waiting for $what. ${describe()} failures=$failures")
    }

    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    private fun pathOf(name: String): String {
        val route = if (name.startsWith("film-")) "v" else "s"
        // The phone's routes carry 22-character tokens.
        return "/$route/" + name.replace(Regex("[^A-Za-z0-9]"), "").padEnd(22, 'x').take(22)
    }

    private companion object {
        const val TAG = "FlickSubtitleTest"
        const val MEDIA_ID = "subtitle-device-test"
        const val WAIT_MS = 15_000L
        const val SETTLE_MS = 1_500L
        const val FILM_LINE = "Film own line"
        const val A_LINE = "Attached line, café"
        const val B_LINE = "Second subtitle line"
        const val NO_LINE = ""
        val FILMS = listOf("film-default.mkv", "film-forced.mkv", "film-plain.mp4", "film-timedtext.mp4")
        val SUBTITLES = listOf("attached-a.srt", "attached-b.vtt")
    }

    private val ATTACHED_A get() = ExternalSubtitle(server.origin + pathOf("attached-a.srt"), "attached-a.srt", "en")
    private val ATTACHED_B get() = ExternalSubtitle(server.origin + pathOf("attached-b.vtt"), "attached-b.vtt", "en")
}
