package com.flick.sender.logs.upload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class OutboxTest {

    @get:Rule val temp = TemporaryFolder()

    private val states by lazy { UploadStateStore(temp.root) }
    private val outboxDir by lazy { File(temp.root, "outbox") }

    private fun batch(
        name: String,
        vararg sizes: Int,
        cursors: Map<String, Cursor> = mapOf("phone/log" to Cursor(9L, 1)),
        named: List<String> = emptyList(),
    ) = BuiltBatch(name, sizes.map { ByteArray(it) { 1 } }, cursors, emptyList(), 1, named)

    @Test
    fun stateRoundTrips() {
        val state = UploadState(
            lastBatchMs = 1L, lastBatch = "20261228T190005Z", lastSuccessMs = 2L, lastUploadMs = 3L,
            lastResult = UploadResult.RATE_LIMITED, lastResultMs = 4L, stopped = UploadStop.REPO_NOT_FOUND,
            tokenExpiry = TokenExpiry.At(5L), cursors = mapOf("phone/log" to Cursor(6L, 2), "dHYtaWQ/system" to Cursor(7L, 0)),
            dropped = listOf("20261201T000000Z", "20261202T000000Z"),
        )
        assertEquals(state, UploadState.decode(UploadState.encode(state)))
        assertEquals(TokenExpiry.None, UploadState.decode(UploadState.encode(UploadState(tokenExpiry = TokenExpiry.None))).tokenExpiry)
        assertEquals(UploadState(), UploadState.decode("garbage\nlastBatch=nope\ncursor.x=a,b\n"))
        assertEquals(state, states.update { state })
        assertEquals(state, states.read())
        assertFalse(File(temp.root, "state.txt.tmp").exists())
        states.delete()
        assertEquals(UploadState(), states.read())
    }

    @Test
    fun aCommitWritesThePartsAndMovesTheCursorsTogether() {
        val outbox = Outbox(outboxDir, states)
        states.update { UploadState(dropped = listOf("20261201T000000Z", "20261202T000000Z"), stopped = UploadStop.REPO_PUBLIC) }
        assertTrue(outbox.commit(batch("20261228T190005Z", 10, 20, named = listOf("20261201T000000Z")), 42L))
        assertEquals(
            listOf("20261228T190005Z-p1of2.txt.gz", "20261228T190005Z-p2of2.txt.gz"),
            outbox.files().map { it.name },
        )
        val state = states.read()
        assertEquals("20261228T190005Z", state.lastBatch)
        assertEquals(42L, state.lastBatchMs)
        assertEquals(mapOf("phone/log" to Cursor(9L, 1)), state.cursors)
        // Only the notes this batch named are cleared; what else is on disk stays.
        assertEquals(listOf("20261202T000000Z"), state.dropped)
        assertEquals(UploadStop.REPO_PUBLIC, state.stopped)
    }

    @Test
    fun recoveryFinishesTheCommittedBatchAndDiscardsAnyOther() {
        val outbox = Outbox(outboxDir, states)
        outboxDir.mkdirs()
        // A crash after the state named batch A, before its parts were renamed; B never committed.
        File(outboxDir, "20261228T190005Z-p1of1.txt.gz.tmp").writeText("a")
        File(outboxDir, "20261229T190005Z-p1of1.txt.gz.tmp").writeText("b")
        outbox.recover("20261228T190005Z")
        assertEquals(listOf("20261228T190005Z-p1of1.txt.gz"), outboxDir.list()!!.sorted())
    }

    @Test
    fun aFailedCommitLeavesNoPartsAndNoCursors() {
        val blocker = temp.newFile("not-a-dir")
        val outbox = Outbox(blocker, states)
        assertFalse(outbox.commit(batch("20261228T190005Z", 10), 1L))
        assertNull(states.read().lastBatch)
    }

    @Test
    fun drainsOldestBatchFirstThenByPartNumber() {
        val outbox = Outbox(outboxDir, states)
        outboxDir.mkdirs()
        for (name in listOf(
            "20261229T000000Z-p10of12.txt.gz", "20261229T000000Z-p2of12.txt.gz", "20261228T000000Z-p1of1.txt.gz",
            "notes.txt", "20261229T000000Z-p3of2.txt.gz",
        )) {
            File(outboxDir, name).writeText("x")
        }
        assertEquals(
            listOf("20261228T000000Z-p1of1.txt.gz", "20261229T000000Z-p2of12.txt.gz", "20261229T000000Z-p10of12.txt.gz"),
            outbox.files().map { it.name },
        )
    }

    @Test
    fun overTheCapTheOldestWholeBatchGoesButNeverTheNewest() {
        val outbox = Outbox(outboxDir, states, capBytes = 100)
        assertTrue(outbox.commit(batch("20261226T000000Z", 30, 30), 1L))
        assertTrue(outbox.commit(batch("20261227T000000Z", 30), 2L))
        assertEquals(emptyList<String>(), outbox.trim())
        assertTrue(outbox.commit(batch("20261228T000000Z", 30), 3L))
        assertEquals(listOf("20261226T000000Z"), outbox.trim())
        assertEquals(listOf("20261227T000000Z", "20261228T000000Z"), outbox.files().map { it.batch })

        val alone = Outbox(File(temp.root, "alone"), states, capBytes = 10)
        assertTrue(alone.commit(batch("20261230T000000Z", 50), 4L))
        assertEquals(emptyList<String>(), alone.trim())
        assertEquals(1, alone.files().size)
    }

    @Test
    fun outboxNamesParse() {
        assertEquals(Triple("20261228T190005Z", 2, 3), Outbox.parse("20261228T190005Z-p2of3.txt.gz"))
        assertNull(Outbox.parse("20261228T190005Z-p0of3.txt.gz"))
        assertNull(Outbox.parse("20261228T190005Z-p4of3.txt.gz"))
        assertNull(Outbox.parse("20261228T190005Z-p1of1.txt.gz.tmp"))
    }
}
