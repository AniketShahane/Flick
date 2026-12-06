package com.flick.sender.library

/**
 * The finished TV thumbnails, so a repeat ask costs a map lookup instead of a still search,
 * a hardware-to-software copy, a scale and a JPEG quality loop — and, on a cold still
 * cache, a frame decoded out of the 4K source. The TV keeps only its own 120 in memory, so
 * it asks again across sessions and while scrolling.
 *
 * Bounded by count and by bytes; least recently used goes first. Only successes are held:
 * a miss can be a still that is not decodable YET (a file still being copied in), and
 * remembering it would hide the frame once it is. Thread-safe, because the thumbnail
 * answers run on the IO dispatcher several at a time.
 */
internal class ThumbJpegCache(
    private val maxEntries: Int = MAX_ENTRIES,
    private val maxBytes: Long = MAX_BYTES,
) {
    /**
     * A file's identity for this purpose. MediaStore's modification time and size are in
     * it so an edited or replaced file — same row, same uri — never serves its old frame.
     */
    data class Key(val uri: String, val rowId: Long, val dateModifiedSeconds: Long, val sizeBytes: Long)

    private val entries = LinkedHashMap<Key, ByteArray>(16, 0.75f, true)
    private var bytes = 0L

    fun get(key: Key): ByteArray? = synchronized(entries) { entries[key] }

    fun put(key: Key, jpeg: ByteArray) {
        if (jpeg.isEmpty() || jpeg.size > maxBytes) return
        synchronized(entries) {
            entries.put(key, jpeg)?.let { bytes -= it.size }
            bytes += jpeg.size
            val oldest = entries.entries.iterator()
            while ((entries.size > maxEntries || bytes > maxBytes) && oldest.hasNext()) {
                val eldest = oldest.next()
                if (eldest.key == key) continue
                bytes -= eldest.value.size
                oldest.remove()
            }
        }
    }

    val size: Int get() = synchronized(entries) { entries.size }
    val totalBytes: Long get() = synchronized(entries) { bytes }

    companion object {
        /** More than the TV's own 120, so a scroll back through its evictions still hits here. */
        const val MAX_ENTRIES = 200

        /** 200 thumbnails at the 16 KiB frame ceiling, rounded up. */
        const val MAX_BYTES = 3_500_000L
    }
}
