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
 */
@RunWith(AndroidJUnit4::class)
class AudioTracksDeviceTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private lateinit var player: ExoPlayer
    private val choice = AtomicReference<AudioTrackChoice?>(null)
    private val reapplied = AtomicInteger(0)
    private val error = AtomicReference<PlaybackException?>(null)

    @Before fun setUp() {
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
            player.setMediaItem(MediaItem.fromUri(ASSET))
            player.prepare()
            player.play()
        }

        // 1. The listing: two entries, the right languages, the default selected.
        val first = awaitListing("two audio tracks") { it.size == 2 && it.any { t -> t.selected } }
        assertEquals(listOf("en", "hi"), first.map { it.language })
        assertEquals(listOf(true, true), first.map { it.supported })
        assertEquals(0, first.single { it.selected }.index)
        assertEquals(MimeTypes.AUDIO_AAC, first[1].mimeType)
        awaitPosition("playback to start", aboveMs = 300L)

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
        val afterPickMs = awaitPosition("playback past the switch", aboveMs = beforePickMs + 400L)
        assertTrue("position went backwards across the switch", afterPickMs >= beforePickMs)
        assertNull(error.get())
        assertEquals(Player.STATE_READY, onMain { player.playbackState })

        // A second pick of the same track changes nothing.
        assertEquals(AudioTrackPick.ALREADY_SELECTED, onMain { pickAudioTrack(player, 1).first })

        // 3. The in-place reload a subtitle attach performs: same film, a merged source,
        // position kept. The choice must still be the selected track afterwards.
        val beforeReloadMs = onMain { player.currentPosition }
        onMain {
            val item = MediaItem.Builder()
                .setUri(ASSET)
                .setSubtitleConfigurations(
                    listOf(
                        MediaItem.SubtitleConfiguration.Builder(Uri.parse(SUBTITLE))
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
        awaitPosition("playback past the reload", aboveMs = beforeReloadMs + 300L)
        assertNull(error.get())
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

    private fun awaitPosition(what: String, aboveMs: Long): Long {
        val deadline = SystemClock.uptimeMillis() + TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            error.get()?.let { throw AssertionError("player error while waiting for $what", it) }
            val position = onMain { player.currentPosition }
            if (position > aboveMs) return position
            SystemClock.sleep(POLL_MS)
        }
        throw AssertionError("timed out waiting for $what (above $aboveMs ms)")
    }

    private companion object {
        const val ASSET = "asset:///dual_audio.mp4"
        const val SUBTITLE = "asset:///dual_audio.srt"
        const val TIMEOUT_MS = 10_000L
        const val POLL_MS = 50L
    }
}
