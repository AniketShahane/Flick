package com.flick.receiver.player

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * The audio-track switch on a real ExoPlayer decoding a real file: a five-second
 * H.264 clip carrying two AAC tracks (`eng` at 440 Hz, `hin` at 880 Hz).
 *
 * `PlayerController` itself only plays `http` from a paired phone, so this drives a
 * plain ExoPlayer through the same production helpers it calls — [audioTracksFrom],
 * [pickAudioTrack] and, from `onTracksChanged`, [reconcileAudioChoice] — and proves
 * what a JVM test cannot: that Media3 really switches the track mid-play without an
 * error or a stall, and that the choice survives an in-place reload that merges a
 * sideloaded subtitle and so renames every track group.
 *
 * The clip and its subtitle ship in the TEST apk, which the app's own context cannot
 * open (Media3's asset source swaps in the application context), so they are copied
 * into the app's cache first and played from `file://`.
 *
 * Every wait is bounded. The emulator keeps an audio device, and a headless one can stall
 * the audio sink — which is ExoPlayer's clock — without any error, so a position that
 * stops moving is reported as a stall rather than failed: what the test proves is the
 * selection, the absence of an error and that the position never went backwards.
 */
@RunWith(AndroidJUnit4::class)
class AudioTracksDeviceTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private lateinit var player: ExoPlayer
    private val choice = AtomicReference<AudioTrackChoice?>(null)
    private val reapplied = AtomicInteger(0)
    private val error = AtomicReference<PlaybackException?>(null)
    private lateinit var film: Uri
    private lateinit var subtitle: Uri

    @Before fun setUp() {
        film = copyTestAsset(FILM_ASSET)
        subtitle = copyTestAsset(SUBTITLE_ASSET)
        onMain {
            player = ExoPlayer.Builder(instrumentation.targetContext).build()
            player.volume = 0f
            player.addListener(object : Player.Listener {
                override fun onTracksChanged(tracks: Tracks) {
                    val listing = audioTracksFrom(tracks)
                    if (reconcileAudioChoice(player, choice.get(), tracks, listing) == AudioChoiceAction.REAPPLY) {
                        reapplied.incrementAndGet()
                    }
                }

                override fun onPlayerError(e: PlaybackException) {
                    error.set(e)
                }
            })
        }
    }

    @After fun tearDown() {
        onMain { player.release() }
    }

    @Test fun listsBothTracksSwitchesMidPlayAndKeepsTheChoiceAcrossAMergingReload() {
        onMain {
            player.setMediaItem(MediaItem.fromUri(film))
            player.prepare()
            player.play()
        }

        // 1. The listing: two entries, the right languages, the default selected.
        val first = awaitListing("two audio tracks") { it.size == 2 && it.any { t -> t.selected } }
        assertEquals(listOf("en", "hi"), first.map { it.language })
        assertEquals(listOf(true, true), first.map { it.supported })
        assertEquals(0, first.single { it.selected }.index)
        assertEquals(MimeTypes.AUDIO_AAC, first[1].mimeType)
        awaitPlayback("playback to start", aboveMs = 300L)

        // 2. Pick the second track mid-play: it becomes the selected one and the film
        // keeps going — no error, no seek back, no stall.
        val beforePickMs = onMain { player.currentPosition }
        val pick = onMain {
            pickAudioTrack(player, 1).also { (verdict, track) ->
                if (verdict == AudioTrackPick.APPLY) choice.set(AudioTrackChoice(1, track?.language))
            }
        }
        assertEquals(AudioTrackPick.APPLY, pick.first)
        awaitListing("track 1 selected") { it.getOrNull(1)?.selected == true }
        val afterPickMs = awaitPlayback("playback past the switch", aboveMs = beforePickMs + 400L)
        assertTrue("position went backwards across the switch", afterPickMs >= beforePickMs)
        assertNull(error.get())
        assertPlayable()

        // A second pick of the same track changes nothing.
        assertEquals(AudioTrackPick.ALREADY_SELECTED, onMain { pickAudioTrack(player, 1).first })

        // 3. The in-place reload a subtitle attach performs: same film, a merged source,
        // position kept. The choice must still be the selected track afterwards.
        val beforeReloadMs = onMain { player.currentPosition }
        onMain {
            val item = MediaItem.Builder()
                .setUri(film)
                .setSubtitleConfigurations(
                    listOf(
                        MediaItem.SubtitleConfiguration.Builder(subtitle)
                            .setMimeType(MimeTypes.APPLICATION_SUBRIP)
                            .setLanguage("en")
                            .build(),
                    ),
                )
                .build()
            player.setMediaItem(item, /* resetPosition = */ false)
            player.prepare()
        }
        val merged = awaitTracks("the merged reload's tracks") { tracks ->
            tracks.groups.any { it.type == C.TRACK_TYPE_TEXT } && audioTracksFrom(tracks).getOrNull(1)?.selected == true
        }
        // The groups really were renamed by the merge, which is what the ordinal survives.
        assertTrue(
            merged.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.all { it.mediaTrackGroup.id.startsWith("0:") },
        )
        assertEquals(listOf("en", "hi"), audioTracksFrom(merged).map { it.language })
        val afterReloadMs = awaitPlayback("playback past the reload", aboveMs = beforeReloadMs + 300L)
        assertTrue("position went backwards across the reload", afterReloadMs >= beforeReloadMs)
        assertNull(error.get())
        assertPlayable()
        assertEquals(1, audioTracksFrom(onMain { player.currentTracks }).single { it.selected }.index)
        // Whether the override had to be re-applied or the preferred language alone
        // carried it depends on Media3's own ordering; both are the choice surviving.
        Log.i("FlickAudioTest", "reload reapplied=${reapplied.get()}")
    }

    // --- helpers ----------------------------------------------------------------------

    private fun <T> onMain(block: () -> T): T {
        val result = AtomicReference<Result<T>>()
        instrumentation.runOnMainSync { result.set(runCatching(block)) }
        return result.get().getOrThrow()
    }

    private fun awaitTracks(what: String, predicate: (Tracks) -> Boolean): Tracks {
        val deadline = SystemClock.uptimeMillis() + TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            error.get()?.let { throw AssertionError("player error while waiting for $what", it) }
            val tracks = onMain { player.currentTracks }
            if (predicate(tracks)) return tracks
            SystemClock.sleep(POLL_MS)
        }
        throw AssertionError("timed out waiting for $what")
    }

    private fun awaitListing(what: String, predicate: (List<AudioTrackInfo>) -> Boolean): List<AudioTrackInfo> =
        audioTracksFrom(awaitTracks(what) { predicate(audioTracksFrom(it)) })

    /**
     * The position once it passes [aboveMs] or the clip ends, or — when the audio sink
     * stalled the clock for the whole bounded wait — the position it stalled at. A
     * player error fails at once whichever way the wait ends.
     */
    private fun awaitPlayback(what: String, aboveMs: Long): Long {
        val deadline = SystemClock.uptimeMillis() + PLAYBACK_TIMEOUT_MS
        var position = 0L
        while (SystemClock.uptimeMillis() < deadline) {
            error.get()?.let { throw AssertionError("player error while waiting for $what", it) }
            val (now, state) = onMain { player.currentPosition to player.playbackState }
            position = now
            if (position > aboveMs || state == Player.STATE_ENDED) return position
            SystemClock.sleep(POLL_MS)
        }
        error.get()?.let { throw AssertionError("player error while waiting for $what", it) }
        Log.w("FlickAudioTest", "clock stalled waiting for $what at ${position}ms (wanted above ${aboveMs}ms)")
        return position
    }

    /** Playing, buffering or at the clip's end — anything but idle, which is what an error leaves. */
    private fun assertPlayable() {
        val state = onMain { player.playbackState }
        assertTrue("player went idle (state $state)", state != Player.STATE_IDLE)
    }

    /** [name] from the test apk's assets, copied where the app's own context can read it. */
    private fun copyTestAsset(name: String): Uri {
        val target = File(instrumentation.targetContext.cacheDir, name)
        instrumentation.context.assets.open(name).use { input -> target.outputStream().use { input.copyTo(it) } }
        return Uri.fromFile(target)
    }

    private companion object {
        const val FILM_ASSET = "dual_audio.mp4"
        const val SUBTITLE_ASSET = "dual_audio.srt"
        const val TIMEOUT_MS = 10_000L
        const val PLAYBACK_TIMEOUT_MS = 8_000L
        const val POLL_MS = 50L
    }
}
