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
 * sideloaded subtitle and so renames every track group. Before that reload the pick's
 * preferred language is taken off the player, leaving only its override — which the
 * renamed groups no longer match — so the choice can come back only through
 * [reconcileAudioChoice]'s re-apply, and the test proves that it ran.
 *
 * The clip and its subtitle ship in the TEST apk, which the app's own context cannot
 * open (Media3's asset source swaps in the application context), so they are copied
 * into the app's cache first and played from `file://`.
 *
 * Every wait is bounded. The emulator keeps an audio device, and a headless one can stall
 * the audio sink — which is ExoPlayer's clock — without any error. Only that one shape is
 * tolerated: a player that is READY and meant to play while its position stands still is
 * reported as a stall rather than failed. A player still buffering, idle or in error when
 * the wait runs out fails, and every phase ends by re-asserting READY (or ENDED).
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

        // Take the pick's preferred language off the player and keep only its override.
        // The override still matches the groups playing now, so nothing changes here; after
        // the merging reload it matches none, and the selector alone would go back to the
        // default track — only the re-apply can bring the choice back.
        onMain {
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setPreferredAudioLanguages()
                .build()
        }
        val parameters = onMain { player.trackSelectionParameters }
        assertTrue("preferred audio language not cleared", parameters.preferredAudioLanguages.isEmpty())
        assertTrue("override lost with the language", parameters.overrides.values.any { it.type == C.TRACK_TYPE_AUDIO })
        awaitListing("track 1 still selected on its override alone") { it.getOrNull(1)?.selected == true }
        assertPlayable()
        val reappliedBeforeReload = reapplied.get()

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
        val reappliedOnReload = reapplied.get() - reappliedBeforeReload
        Log.i("FlickAudioTest", "reload reapplied=$reappliedOnReload")
        assertTrue("the choice came back without the re-apply", reappliedOnReload > 0)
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
     * The position once it passes [aboveMs] with the player READY, or once the clip ends.
     * When the bounded wait runs out, only the emulator's audio-clock stall — READY, meant
     * to play, position frozen — is tolerated, and returns the position it stalled at; a
     * player still buffering, idle or in error fails.
     */
    private fun awaitPlayback(what: String, aboveMs: Long): Long {
        val deadline = SystemClock.uptimeMillis() + PLAYBACK_TIMEOUT_MS
        var position = 0L
        var state = Player.STATE_IDLE
        var playWhenReady = false
        while (SystemClock.uptimeMillis() < deadline) {
            error.get()?.let { throw AssertionError("player error while waiting for $what", it) }
            val snapshot = onMain { Triple(player.currentPosition, player.playbackState, player.playWhenReady) }
            position = snapshot.first
            state = snapshot.second
            playWhenReady = snapshot.third
            if (state == Player.STATE_ENDED) return position
            if (position > aboveMs && state == Player.STATE_READY) return position
            SystemClock.sleep(POLL_MS)
        }
        error.get()?.let { throw AssertionError("player error while waiting for $what", it) }
        if (state != Player.STATE_READY || !playWhenReady) {
            throw AssertionError(
                "timed out waiting for $what in ${stateName(state)} (playWhenReady=$playWhenReady) at ${position}ms",
            )
        }
        Log.w("FlickAudioTest", "clock stalled waiting for $what at ${position}ms (wanted above ${aboveMs}ms)")
        return position
    }

    /** READY and meant to play, or at the clip's end, with no error — never buffering or idle. */
    private fun assertPlayable() {
        error.get()?.let { throw AssertionError("player error", it) }
        val (state, playWhenReady) = onMain { player.playbackState to player.playWhenReady }
        assertTrue(
            "player not playable: ${stateName(state)} (playWhenReady=$playWhenReady)",
            state == Player.STATE_ENDED || (state == Player.STATE_READY && playWhenReady),
        )
    }

    private fun stateName(state: Int): String = when (state) {
        Player.STATE_IDLE -> "IDLE"
        Player.STATE_BUFFERING -> "BUFFERING"
        Player.STATE_READY -> "READY"
        Player.STATE_ENDED -> "ENDED"
        else -> "state $state"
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
