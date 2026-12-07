package com.flick.sender.media

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class VideoNamesMemoTest {

    @Before fun clear() = VideoNames.clearMemoForTest()

    @After fun clearAfter() = VideoNames.clearMemoForTest()

    @Test fun aRepeatedNameIsAnsweredFromTheMemo() {
        val first = VideoNames.parse("Example.Movie.2024.2160p.WEB.x265-GROUP.mkv")
        val second = VideoNames.parse("Example.Movie.2024.2160p.WEB.x265-GROUP.mkv")
        assertSame(first, second)
        assertEquals(1, VideoNames.memoSizeForTest())
    }

    @Test fun theMemoAnswersExactlyWhatTheParserDoes() {
        val names = listOf(
            "Example.Movie.2024.2160p.WEB.x265-GROUP.mkv",
            "Show (2022) - S02E01.mkv",
            "PXL_20240101_120000.mp4",
            "Wedding 2019.mp4",
            "",
            "   ",
            "Movie (2010).mkv",
        )
        for (name in names) {
            assertEquals(name, VideoNames.parseUncached(name), VideoNames.parse(name))
            assertEquals(name, VideoNames.parseUncached(name), VideoNames.parse(name))
        }
    }

    @Test fun theMemoStaysBounded() {
        repeat(VideoNames.PARSE_MEMO_CAPACITY + 500) { VideoNames.parse("Film Number $it (2001).mkv") }
        assertEquals(VideoNames.PARSE_MEMO_CAPACITY, VideoNames.memoSizeForTest())
    }

    @Test fun theLeastRecentlyUsedNameIsTheOneEvicted() {
        val kept = VideoNames.parse("Kept (2001).mkv")
        repeat(VideoNames.PARSE_MEMO_CAPACITY - 1) { VideoNames.parse("Filler $it (2001).mkv") }
        // Touched again, so the next arrival evicts the oldest filler instead.
        VideoNames.parse("Kept (2001).mkv")
        VideoNames.parse("One more (2001).mkv")
        assertSame(kept, VideoNames.parse("Kept (2001).mkv"))
    }

    @Test fun concurrentCallersAllGetTheParserAnswer() {
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        val failures = java.util.concurrent.ConcurrentLinkedQueue<String>()
        try {
            val jobs = (0 until 8).map { worker ->
                pool.submit {
                    start.await()
                    repeat(2_000) { i ->
                        val name = "Film ${(i + worker) % 3_000} (1999).mkv"
                        if (VideoNames.parse(name) != VideoNames.parseUncached(name)) failures.add(name)
                    }
                }
            }
            start.countDown()
            jobs.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(emptyList<String>(), failures.toList())
        org.junit.Assert.assertTrue(VideoNames.memoSizeForTest() <= VideoNames.PARSE_MEMO_CAPACITY)
    }
}
