package com.flick.sender.logs

import com.flick.sender.update.UpdateAuth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LogsProtocolTest {

    private fun proof(role: String) = LogsAuth.proof(
        LogsFixture.KEY, role, LogsFixture.TV_ID, LogsFixture.KEY_ID, LogsFixture.CLIENT_NONCE,
        LogsFixture.SERVER_NONCE, LogsFixture.PEER_IP, LogsFixture.HOST, LogsFixture.PORT,
    )

    @Test
    fun theProofsMatchTheContractFixtures() {
        assertEquals(LogsFixture.CLIENT_PROOF, proof(LogsAuth.CLIENT))
        assertEquals(LogsFixture.SERVER_PROOF, proof(LogsAuth.SERVER))
    }

    @Test
    fun aLogsProofIsNeverAnUpdateProof() {
        val update = UpdateAuth.proof(
            LogsFixture.KEY, UpdateAuth.CLIENT, LogsFixture.TV_ID, LogsFixture.KEY_ID, LogsFixture.CLIENT_NONCE,
            LogsFixture.SERVER_NONCE, LogsFixture.PEER_IP, LogsFixture.HOST, LogsFixture.PORT,
        )
        assertNotEquals(update, proof(LogsAuth.CLIENT))
    }

    @Test
    fun thePhoneFramesAreExact() {
        assertEquals(
            """{"t":"logHello","v":1,"tvId":"${LogsFixture.TV_ID}","keyId":"${LogsFixture.KEY_ID}","clientNonce":"${LogsFixture.CLIENT_NONCE}"}""",
            LogsFrames.hello(LogsFixture.TV_ID, LogsFixture.KEY_ID, LogsFixture.CLIENT_NONCE),
        )
        assertEquals("""{"t":"logRequest","v":1}""", LogsFrames.request())
    }

    @Test
    fun logBeginIsReadAndBounded() {
        val sha = "ab".repeat(32)
        assertEquals(
            TvLogsFrame.Begin(LogBegin(1244, "1.0.1244", 1765246503120L, 81234, 604112, sha)),
            TvLogsFrame.parse(LogsFixture.begin(81234, 604112, sha)),
        )
        assertEquals(TvLogsFrame.Malformed, TvLogsFrame.parse(LogsFixture.begin(0, 10, sha)))
        assertEquals(TvLogsFrame.Malformed, TvLogsFrame.parse(LogsFixture.begin(10, 4_194_305, sha)))
        assertEquals(TvLogsFrame.Malformed, TvLogsFrame.parse(LogsFixture.begin(4_194_305, 10, sha)))
        assertEquals(TvLogsFrame.Malformed, TvLogsFrame.parse(LogsFixture.begin(10, 10, "AB".repeat(32))))
        assertTrue(TvLogsFrame.parse(LogsFixture.begin(4_194_304, 4_194_304, sha)) is TvLogsFrame.Begin)
    }

    @Test
    fun unknownAndWrongVersionFrames() {
        assertEquals(TvLogsFrame.Unknown("logLater"), TvLogsFrame.parse("""{"t":"logLater","v":1}"""))
        assertEquals(TvLogsFrame.Unknown("logLater"), TvLogsFrame.parse("""{"t":"logLater","v":2}"""))
        assertEquals(TvLogsFrame.Malformed, TvLogsFrame.parse("""{"t":"logEnd","v":2}"""))
        assertEquals(TvLogsFrame.Malformed, TvLogsFrame.parse("""[1]"""))
        assertEquals(TvLogsFrame.End, TvLogsFrame.parse("""{"t":"logEnd","v":1,"extra":true}"""))
    }
}
