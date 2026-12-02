package com.flick.receiver.session

import java.security.MessageDigest

/**
 * The film a cast plays, as far as this TV can tell one cast of it from the next: the
 * phone that sent it and the two facts about the file every `loadMedia` carries. The cast
 * id and the URL are new on every cast, so neither can name it.
 */
internal data class FilmKey(val keyId: String?, val title: String, val durationMs: Long) {
    /** What is stored in place of the title: a viewing record should not name the film. */
    fun digest(): String {
        val bytes = MessageDigest.getInstance("SHA-256")
            .digest("${keyId.orEmpty()}\u0000$title\u0000$durationMs".toByteArray(Charsets.UTF_8))
        return bytes.take(DIGEST_BYTES).joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val DIGEST_BYTES = 16
    }
}

/**
 * Where a film's picture stopped on this TV.
 *
 * [heardMs] is the last position its phone can have been told: where the film was when
 * the control link went, or [positionMs] itself where the link was still up at the end.
 * The two differ by everything this TV did alone afterwards — the buffer it went on to
 * play, or a seek from its own remote.
 */
internal data class ResumePoint(val heardMs: Long, val positionMs: Long, val savedAtEpochMs: Long)

/**
 * Whose position a new cast of a film starts from.
 *
 * The phone only knows the last position this TV reported to it, and a link that breaks
 * stops the reports while the film plays on out of its buffer — fifteen seconds of it at
 * a UHD peak, minutes of it for a light file. A re-cast sent from that last report starts
 * that far before the frame the viewer was left looking at. This TV is the one that knows
 * where the picture stopped, so for the cast that picks the film back up it answers with
 * its own position. Nothing crosses the wire for it: the phone follows the position the
 * state feed reports, as it does after any seek.
 *
 * Pure, because what decides it — a start that is someone starting over, a phone that
 * watched on from somewhere else, a film that had reached its end — cannot be arranged on
 * a TV at will.
 */
internal object ResumePointPolicy {
    /**
     * How far behind [ResumePoint.heardMs] a start may ask and still be the cast that
     * point was kept for. A link that died without closing leaves this TV reading its
     * own loss late, after it has played out what it held, and
     * `BufferBudget.maxBufferMs` is the most that can be; the rest covers the
     * state feed's resting gap and the phone's five-second checkpoint spacing.
     */
    const val HEARD_BEHIND_MS = 195_000L

    /** The phone repeats what it heard, so it is never ahead by more than a sample. */
    const val HEARD_AHEAD_MS = 2_000L

    /** A picture that stopped this close to the end has nothing left to pick up. */
    const val END_GUARD_MS = 5_000L

    const val MAX_AGE_MS = 30L * 24L * 60L * 60L * 1000L

    const val MAX_POINTS = 32

    /** Whether a film that stopped at [positionMs] is worth a point at all. */
    fun keeps(positionMs: Long, durationMs: Long): Boolean =
        positionMs > 0L && (durationMs <= 0L || positionMs < durationMs - END_GUARD_MS)

    /**
     * The position a cast asking for [requestedMs] starts at.
     *
     * Zero is never moved: it is the viewer starting over, or a film with nothing to
     * resume. A start outside the window around what the phone last heard is a position
     * that came from somewhere else — another TV, most likely — and is newer than
     * anything kept here.
     */
    fun startMs(requestedMs: Long, point: ResumePoint?, nowEpochMs: Long): Long {
        if (point == null || requestedMs <= 0L) return requestedMs
        if (nowEpochMs - point.savedAtEpochMs > MAX_AGE_MS) return requestedMs
        if (requestedMs < point.heardMs - HEARD_BEHIND_MS) return requestedMs
        if (requestedMs > point.heardMs + HEARD_AHEAD_MS) return requestedMs
        return point.positionMs
    }
}

/** Where [ResumePoints] outlives the process. One opaque string, written whole. */
interface ResumePointStorage {
    fun load(): String?
    fun save(encoded: String)
}

/**
 * The resume points this TV holds, newest last, one per film per phone.
 *
 * Main-thread only, like the session that feeds it.
 */
class ResumePoints(
    private val storage: ResumePointStorage? = null,
    private val wallClock: () -> Long = System::currentTimeMillis,
) {
    private val points: LinkedHashMap<String, ResumePoint> by lazy { decode(storage?.load()) }

    internal fun startMs(film: FilmKey, requestedMs: Long): Long =
        ResumePointPolicy.startMs(requestedMs, points[film.digest()], wallClock())

    /** The film's picture stopped at [positionMs]; [heardMs] is [ResumePoint.heardMs]. */
    internal fun onStopped(film: FilmKey, heardMs: Long, positionMs: Long) {
        val digest = film.digest()
        if (!ResumePointPolicy.keeps(positionMs, film.durationMs)) {
            if (points.remove(digest) != null) persist()
            return
        }
        points.remove(digest)
        points[digest] = ResumePoint(heardMs, positionMs, wallClock())
        while (points.size > ResumePointPolicy.MAX_POINTS) points.remove(points.keys.first())
        persist()
    }

    /** The film is on screen again: its position is the live player's from here on. */
    internal fun forget(film: FilmKey) {
        if (points.remove(film.digest()) != null) persist()
    }

    private fun persist() {
        storage?.save(points.entries.joinToString("\n") { (digest, point) ->
            "$digest ${point.heardMs} ${point.positionMs} ${point.savedAtEpochMs}"
        })
    }

    private fun decode(encoded: String?): LinkedHashMap<String, ResumePoint> {
        val decoded = LinkedHashMap<String, ResumePoint>()
        encoded?.lineSequence()?.forEach { line ->
            val fields = line.split(' ')
            if (fields.size != 4 || fields[0].isEmpty()) return@forEach
            val heardMs = fields[1].toLongOrNull() ?: return@forEach
            val positionMs = fields[2].toLongOrNull() ?: return@forEach
            val savedAtEpochMs = fields[3].toLongOrNull() ?: return@forEach
            decoded[fields[0]] = ResumePoint(heardMs, positionMs, savedAtEpochMs)
        }
        return decoded
    }
}
