package com.flick.receiver.logs

import com.flick.receiver.net.StrictJson
import com.flick.receiver.net.StrictJsonValue
import com.flick.receiver.update.UpdateAuth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class LogsFramesTest {

    private val key = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
    private val tvId = "dHYtaWQtMDAwMDAwMDAwMA"
    private val keyId = "a2V5LWlkLTAwMDAwMDAwMA"
    private val clientNonce = "Y2xpZW50LW5vbmNlLTAwMA"
    private val serverNonce = "c2VydmVyLW5vbmNlLTAwMA"
    private val sha = "a".repeat(64)

    @Test
    fun proofsMatchTheContractFixtures() {
        assertEquals(
            "TzQ8l8nXxgzMalXf0LnU2mTfXZUBZa-LQwOtuOrX7SU",
            LogsAuth.proof(key, "client", tvId, keyId, clientNonce, serverNonce, "192.168.1.20", "192.168.1.30", 42421),
        )
        assertEquals(
            "Qlvd3MqWHv6tzmXNBuOrbaUDBwQA6ZM0ViXPfZbu1sI",
            LogsAuth.proof(key, "server", tvId, keyId, clientNonce, serverNonce, "192.168.1.20", "192.168.1.30", 42421),
        )
    }

    @Test
    fun theTranscriptIsDomainSeparatedFromTheUpdateChannel() {
        val logs = LogsAuth.proof(key, "client", tvId, keyId, clientNonce, serverNonce, "192.168.1.20", "192.168.1.30", 42421)
        val update = UpdateAuth.proof(key, "client", tvId, keyId, clientNonce, serverNonce, "192.168.1.20", "192.168.1.30", 42421)
        assertNotEquals(update, logs)
        val transcript = LogsAuth.transcript("client", tvId, keyId, clientNonce, serverNonce, "192.168.1.20", "192.168.1.30", 42421)
        assertEquals(13, transcript[3].toInt())
        assertEquals("Flick-Logs-V1", String(transcript, 4, 13, Charsets.UTF_8))
    }

    @Test
    fun theHandshakeFramesAndTheRequestParse() {
        assertEquals(
            LogsPhoneFrame.Hello(tvId, keyId, clientNonce),
            LogsPhoneFrame.parse("""{"t":"logHello","v":1,"tvId":"$tvId","keyId":"$keyId","clientNonce":"$clientNonce"}"""),
        )
        val proof = "TzQ8l8nXxgzMalXf0LnU2mTfXZUBZa-LQwOtuOrX7SU"
        assertEquals(
            LogsPhoneFrame.Proof(clientNonce, serverNonce, proof),
            LogsPhoneFrame.parse("""{"t":"logProof","v":1,"clientNonce":"$clientNonce","serverNonce":"$serverNonce","proof":"$proof"}"""),
        )
        assertEquals(LogsPhoneFrame.Request, LogsPhoneFrame.parse("""{"t":"logRequest","v":1}"""))
        assertEquals(LogsPhoneFrame.Request, LogsPhoneFrame.parse("""{"t":"logRequest","v":1,"later":{"x":[1]}}"""))
    }

    @Test
    fun malformedKnownFramesAreMalformed() {
        val malformed = listOf(
            """{"t":"logRequest","v":2}""",
            """{"t":"logRequest"}""",
            """{"t":"logRequest","v":"1"}""",
            """{"t":"logRequest","v":1.0}""",
            """{"t":"logRequest","v":1,"v":1}""",
            """{"t":"logHello","v":1,"tvId":"short","keyId":"$keyId","clientNonce":"$clientNonce"}""",
            """{"t":"logHello","v":1,"keyId":"$keyId","clientNonce":"$clientNonce"}""",
            """{"t":"logProof","v":1,"clientNonce":"$clientNonce","serverNonce":"$serverNonce","proof":"tooShort"}""",
            """{"t":"logBegin","v":2}""",
            """[1]""",
            """{"t":1,"v":1}""",
            """{"v":1}""",
            "not json",
            """{"t":"logRequest","v":1} trailing""",
            """{"t":"logRequest","v":1,"pad":"${"x".repeat(16_400)}"}""",
        )
        for (text in malformed) assertEquals(text.take(80), LogsPhoneFrame.Malformed, LogsPhoneFrame.parse(text))
    }

    @Test
    fun unknownTypesAreUnknownWhateverTheirVersion() {
        assertEquals(LogsPhoneFrame.Unknown("logLater"), LogsPhoneFrame.parse("""{"t":"logLater","v":1}"""))
        assertEquals(LogsPhoneFrame.Unknown("logLater"), LogsPhoneFrame.parse("""{"t":"logLater","v":9}"""))
        assertEquals(LogsPhoneFrame.Unknown("updHello"), LogsPhoneFrame.parse("""{"t":"updHello","v":1}"""))
    }

    @Test
    fun theTvsOwnFrameTypesAreKnownButOutOfPlace() {
        for (type in listOf("logChallenge", "logReady", "logDenied", "logBegin", "logEnd", "logFailed")) {
            assertEquals(LogsPhoneFrame.OutOfPlace(type), LogsPhoneFrame.parse("""{"t":"$type","v":1}"""))
        }
    }

    @Test
    fun theTvFramesAreStrictJsonInFieldOrder() {
        assertEquals(
            """{"t":"logBegin","v":1,"versionCode":1244,"versionName":"1.0.1244","nowMs":1765246503120,"size":81234,"rawSize":604112,"sha256":"$sha"}""",
            LogsFrames.begin(1244, "1.0.1244", 1_765_246_503_120, 81_234, 604_112, sha),
        )
        assertEquals("""{"t":"logEnd","v":1}""", LogsFrames.end())
        assertEquals("""{"t":"logFailed","v":1}""", LogsFrames.failed())
        assertEquals("""{"t":"logDenied","v":1}""", LogsFrames.denied())
        assertEquals("""{"t":"logReady","v":1,"serverNonce":"$serverNonce","proof":"p"}""", LogsFrames.ready(serverNonce, "p"))
        val challenge = StrictJson.objectOnly(
            LogsFrames.challenge(tvId, keyId, clientNonce, serverNonce, "192.168.1.20", "192.168.1.30", 42421),
        )!!
        assertEquals(
            listOf("t", "v", "tvId", "keyId", "clientNonce", "serverNonce", "peerIp", "serverHost", "serverPort"),
            challenge.fields.keys.toList(),
        )
        assertEquals(StrictJsonValue.Str("logChallenge"), challenge.fields["t"])
        assertEquals(StrictJsonValue.Num("42421"), challenge.fields["serverPort"])
    }
}
