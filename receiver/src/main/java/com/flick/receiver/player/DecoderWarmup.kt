package com.flick.receiver.player

import android.os.SystemClock
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import com.flick.receiver.util.FlickLog
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Fills Media3's process-wide decoder cache before the first cast, which would
 * otherwise pay the cold codec-list walk on the playback thread on its way to first
 * frame. The keys are the ones Media3's renderers ask for: clear content, so never
 * secure; tunneling off, yet the video renderer's format check also asks the tunneling
 * variant of every video type it supports; and an Atmos track asks for E-AC-3 JOC before
 * it falls back to E-AC-3.
 *
 * Delayed so it does not compete with the app's own first frames, and at normal priority:
 * the cache is one synchronized lock, and a cast that queues behind a background-group
 * thread would wait longer than one that filled it itself.
 */
object DecoderWarmup {
    private const val START_DELAY_MS = 2_000L

    /** (mime, tunneling); secure is always false. */
    private val LOOKUPS = listOf(
        MimeTypes.VIDEO_DOLBY_VISION to false,
        MimeTypes.VIDEO_DOLBY_VISION to true,
        MimeTypes.VIDEO_H265 to false,
        MimeTypes.VIDEO_H265 to true,
        MimeTypes.VIDEO_H264 to false,
        MimeTypes.VIDEO_H264 to true,
        MimeTypes.AUDIO_E_AC3_JOC to false,
        MimeTypes.AUDIO_E_AC3 to false,
        MimeTypes.AUDIO_AC3 to false,
        MimeTypes.AUDIO_AAC to false,
    )

    private val started = AtomicBoolean(false)

    fun startOnce() {
        if (!started.compareAndSet(false, true)) return
        Thread({
            try {
                Thread.sleep(START_DELAY_MS)
            } catch (_: InterruptedException) {
                return@Thread
            }
            val startedAt = SystemClock.elapsedRealtime()
            var decoders = 0
            for ((mime, tunneling) in LOOKUPS) {
                runCatching { MediaCodecUtil.getDecoderInfos(mime, false, tunneling) }
                    .onSuccess { decoders += it.size }
            }
            FlickLog.i(
                "player",
                "decoderWarmup ms=${SystemClock.elapsedRealtime() - startedAt} lookups=${LOOKUPS.size} decoders=$decoders",
            )
        }, "flick-decoder-warm").apply { isDaemon = true }.start()
    }
}
