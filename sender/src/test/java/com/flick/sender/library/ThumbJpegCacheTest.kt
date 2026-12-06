package com.flick.sender.library

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ThumbJpegCacheTest {

    @Test fun aRepeatAskIsServedFromTheCache() {
        val cache = ThumbJpegCache()
        val jpeg = bytes(1_000)
        cache.put(key(1), jpeg)

        assertSame(jpeg, cache.get(key(1)))
    }

    /** An edited file keeps its row and its uri; its old frame must not come back. */
    @Test fun anEditedOrResizedFileIsADifferentKey() {
        val cache = ThumbJpegCache()
        cache.put(key(1), bytes(1_000))

        assertNull(cache.get(key(1).copy(dateModifiedSeconds = 1_700_000_001L)))
        assertNull(cache.get(key(1).copy(sizeBytes = 9_999L)))
        assertNull(cache.get(key(1).copy(uri = "content://media/external/video/media/2")))
        assertNotEquals(key(1), key(1).copy(rowId = 2L))
    }

    @Test fun theLeastRecentlyUsedGoesFirstWhenTheCountIsFull() {
        val cache = ThumbJpegCache(maxEntries = 3, maxBytes = Long.MAX_VALUE)
        cache.put(key(1), bytes(10))
        cache.put(key(2), bytes(10))
        cache.put(key(3), bytes(10))
        // Asking again makes 1 recent, so 2 is now the eldest.
        cache.get(key(1))

        cache.put(key(4), bytes(10))

        assertEquals(3, cache.size)
        assertNull(cache.get(key(2)))
        assertArrayEquals(bytes(10), cache.get(key(1)))
        assertArrayEquals(bytes(10), cache.get(key(3)))
        assertArrayEquals(bytes(10), cache.get(key(4)))
    }

    @Test fun theByteBudgetEvictsToo() {
        val cache = ThumbJpegCache(maxEntries = 100, maxBytes = 25)
        cache.put(key(1), bytes(10))
        cache.put(key(2), bytes(10))
        cache.put(key(3), bytes(10))

        assertEquals(2, cache.size)
        assertEquals(20L, cache.totalBytes)
        assertNull(cache.get(key(1)))
    }

    @Test fun replacingAnEntryAccountsItsBytesOnce() {
        val cache = ThumbJpegCache(maxEntries = 10, maxBytes = 100)
        cache.put(key(1), bytes(40))
        cache.put(key(1), bytes(30))

        assertEquals(1, cache.size)
        assertEquals(30L, cache.totalBytes)
    }

    @Test fun nothingEmptyOrOverBudgetIsHeld() {
        val cache = ThumbJpegCache(maxEntries = 10, maxBytes = 100)
        cache.put(key(1), ByteArray(0))
        cache.put(key(2), bytes(101))

        assertEquals(0, cache.size)
    }

    @Test fun theDefaultsHoldTwoHundredFullSizeThumbnails() {
        assertEquals(200, ThumbJpegCache.MAX_ENTRIES)
        val cache = ThumbJpegCache()
        repeat(201) { cache.put(key(it.toLong()), bytes(LibraryFrames.THUMB_MAX_JPEG_BYTES)) }

        assertEquals(200, cache.size)
        assertNull(cache.get(key(0)))
    }

    @Test fun concurrentAnswersNeverBreakTheBounds() {
        val cache = ThumbJpegCache(maxEntries = 50, maxBytes = 50L * 100)
        val pool = Executors.newFixedThreadPool(8)
        repeat(8) { worker ->
            pool.execute {
                repeat(500) { i ->
                    val k = key(((worker * 500 + i) % 120).toLong())
                    if (cache.get(k) == null) cache.put(k, bytes(100))
                }
            }
        }
        pool.shutdown()
        pool.awaitTermination(10, TimeUnit.SECONDS)

        assertTrue(cache.size <= 50)
        assertEquals(cache.size * 100L, cache.totalBytes)
    }

    private fun key(row: Long) = ThumbJpegCache.Key(
        uri = "content://media/external/video/media/$row",
        rowId = row,
        dateModifiedSeconds = 1_700_000_000L,
        sizeBytes = 4_000_000_000L,
    )

    private fun bytes(n: Int) = ByteArray(n) { 7 }
}
