package com.flick.sender.logs.upload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant

class SectionFilterTest {

    private fun ms(iso: String) = Instant.parse(iso).toEpochMilli()

    @Test
    fun stampsOfEachKind() {
        assertEquals(ms("2026-12-28T19:00:00.120Z"), Stamps.of("2026-12-28T19:00:00.120Z I [ws] up", StampKind.ISO))
        assertEquals(ms("2026-12-28T19:00:00.120Z"), Stamps.of("2026-12-28 19:00:00.120  1234  1240 W Tag: x", StampKind.SYSTEM))
        assertEquals(ms("2024-02-29T23:59:59.999Z"), Stamps.of("2024-02-29T23:59:59.999Z", StampKind.ISO))
        assertEquals(ms("1999-03-01T00:00:00.000Z"), Stamps.of("1999-03-01T00:00:00.000Z e", StampKind.ISO))
        // The wrong shape for its kind, a stack frame, a cut line: no stamp.
        assertNull(Stamps.of("2026-12-28 19:00:00.120 W x", StampKind.ISO))
        assertNull(Stamps.of("2026-12-28T19:00:00.120Z I x", StampKind.SYSTEM))
        assertNull(Stamps.of("    at com.flick.Foo.bar(Foo.kt:1)", StampKind.ISO))
        assertNull(Stamps.of("(… 3 older lines cut)", StampKind.ISO))
        assertNull(Stamps.of("2026-13-28T19:00:00.120Z x", StampKind.ISO))
        assertNull(Stamps.of("2026-12-28T19:00:00.120Z x", StampKind.WHOLE))
        assertEquals(StampKind.WHOLE, StampKind.of("snapshot"))
        assertEquals(StampKind.SYSTEM, StampKind.of("system"))
        assertEquals(StampKind.ISO, StampKind.of("journal"))
        assertEquals(StampKind.ISO, StampKind.of("log"))
        assertEquals(StampKind.ISO, StampKind.of("exits"))
    }

    private fun run(cursor: Cursor?, lines: List<String>, kind: StampKind = StampKind.ISO): Pair<List<String>, SectionFilter> {
        val filter = SectionFilter(cursor, kind)
        return lines.filter(filter::accept) to filter
    }

    private val a = "2026-12-28T10:00:00.000Z"
    private val b = "2026-12-28T11:00:00.000Z"
    private val c = "2026-12-28T12:00:00.000Z"

    @Test
    fun withNoCursorEverythingGoesAndTheCursorEndsOnTheNewestLine() {
        val lines = listOf("(… 2 older lines cut)", "$a one", "$b two", "  trace", "$b three")
        val (kept, filter) = run(null, lines)
        assertEquals(lines, kept)
        assertEquals(Cursor(ms(b), 2), filter.cursor)
        assertNull(filter.gapFromMs)
    }

    @Test
    fun linesAfterTheCursorAndTheRestOfItsMillisecond() {
        val lines = listOf("$a old", "$b first", "$b second", "    at frame", "$b third", "$c new", "  more")
        val (kept, filter) = run(Cursor(ms(b), 1), lines)
        assertEquals(listOf("$b second", "    at frame", "$b third", "$c new", "  more"), kept)
        assertEquals(Cursor(ms(c), 1), filter.cursor)
        assertNull(filter.gapFromMs)
    }

    @Test
    fun nothingNewLeavesTheCursorAndSendsNothing() {
        val lines = listOf("$a old", "$b first", "  frame")
        val (kept, filter) = run(Cursor(ms(b), 1), lines)
        assertEquals(emptyList<String>(), kept)
        assertEquals(Cursor(ms(b), 1), filter.cursor)
        assertEquals(0, filter.kept)
    }

    @Test
    fun moreLinesInTheCursorsMillisecondMoveItsCount() {
        val (kept, filter) = run(Cursor(ms(b), 1), listOf("$b first", "$b second"))
        assertEquals(listOf("$b second"), kept)
        assertEquals(Cursor(ms(b), 2), filter.cursor)
    }

    @Test
    fun unstampedLinesBeforeAnyStampGoOnlyWithoutACursor() {
        val (kept, _) = run(Cursor(ms(a), 1), listOf("(none)", "$b new"))
        assertEquals(listOf("$b new"), kept)
    }

    @Test
    fun aGapWhenTheOldestLineOnHandIsAfterTheCursor() {
        val (kept, filter) = run(Cursor(ms(a), 1), listOf("$b first", "$c second"))
        assertEquals(2, kept.size)
        assertEquals(ms(a), filter.gapFromMs)
        assertEquals(ms(b), filter.oldestMs)
    }

    @Test
    fun exitsAreNewestFirstAndStillFilteredByStamp() {
        val lines = listOf("$c reason=ANR", "  trace one", "$b reason=CRASH", "$a reason=LOW_MEMORY")
        val (kept, filter) = run(Cursor(ms(b), 1), lines)
        assertEquals(listOf("$c reason=ANR", "  trace one"), kept)
        assertEquals(Cursor(ms(c), 1), filter.cursor)
        // The oldest on hand is read last here, and it is no newer than the cursor.
        assertEquals(ms(a), filter.oldestMs)
        assertNull(filter.gapFromMs)
    }

    @Test
    fun systemLinesUseTheirOwnStamp() {
        val lines = listOf("2026-12-28 10:00:00.000 W old", "2026-12-28 12:00:00.000 W new")
        val (kept, filter) = run(Cursor(ms(a), 1), lines, StampKind.SYSTEM)
        assertEquals(listOf("2026-12-28 12:00:00.000 W new"), kept)
        assertEquals(Cursor(ms(c), 1), filter.cursor)
    }

    @Test
    fun theSnapshotIsAlwaysWholeAndKeepsNoCursor() {
        val (kept, filter) = run(Cursor(ms(c), 9), listOf("app: 1.0", "now: x"), StampKind.WHOLE)
        assertEquals(listOf("app: 1.0", "now: x"), kept)
        assertNull(filter.cursor)
    }
}
