package com.flick.receiver.update

import com.flick.receiver.net.StrictJson
import com.flick.receiver.net.StrictJsonValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateFramesTest {

    private val key = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
    private val tvId = "dHYtaWQtMDAwMDAwMDAwMA"
    private val keyId = "a2V5LWlkLTAwMDAwMDAwMA"
    private val clientNonce = "Y2xpZW50LW5vbmNlLTAwMA"
    private val serverNonce = "c2VydmVyLW5vbmNlLTAwMA"
    private val sha = "a".repeat(64)

    @Test
    fun proofsMatchTheContractFixtures() {
        assertEquals(
            "dZgT8hGb1xsalk3ZgL-3pkmMlVz3jvsRyzvVKK0bhI8",
            UpdateAuth.proof(key, "client", tvId, keyId, clientNonce, serverNonce, "192.168.1.20", "192.168.1.30", 42421),
        )
        assertEquals(
            "JT4draTByt5sTmISiBeXkzcd4-77cpyRzaPOHW6qqPo",
            UpdateAuth.proof(key, "server", tvId, keyId, clientNonce, serverNonce, "192.168.1.20", "192.168.1.30", 42421),
        )
    }

    @Test
    fun theTranscriptIsDomainSeparatedFromTheLibrary() {
        val update = UpdateAuth.proof(key, "client", tvId, keyId, clientNonce, serverNonce, "192.168.1.20", "192.168.1.30", 42421)
        val library = com.flick.receiver.library.LibraryAuth.proof(
            key, "client", tvId, keyId, clientNonce, serverNonce, "192.168.1.20", "192.168.1.30", 42421,
        )
        assertNotEquals(library, update)
        val transcript = UpdateAuth.transcript("client", tvId, keyId, clientNonce, serverNonce, "192.168.1.20", "192.168.1.30", 42421)
        assertEquals(0, transcript[0].toInt())
        assertEquals(15, transcript[3].toInt())
        assertEquals("Flick-Update-V1", String(transcript, 4, 15, Charsets.UTF_8))
    }

    @Test
    fun theHandshakeFramesParse() {
        assertEquals(
            UpdatePhoneFrame.Hello(tvId, keyId, clientNonce),
            UpdatePhoneFrame.parse("""{"t":"updHello","v":1,"tvId":"$tvId","keyId":"$keyId","clientNonce":"$clientNonce"}"""),
        )
        val proof = "dZgT8hGb1xsalk3ZgL-3pkmMlVz3jvsRyzvVKK0bhI8"
        assertEquals(
            UpdatePhoneFrame.Proof(clientNonce, serverNonce, proof),
            UpdatePhoneFrame.parse("""{"t":"updProof","v":1,"clientNonce":"$clientNonce","serverNonce":"$serverNonce","proof":"$proof"}"""),
        )
    }

    @Test
    fun theContractOfferParses() {
        assertEquals(
            UpdatePhoneFrame.Offer(UpdateOffer(1244, "1.0.1244", 13_631_488, sha)),
            UpdatePhoneFrame.parse(offer()),
        )
    }

    @Test
    fun unknownFieldsInAKnownFrameAreIgnored() {
        assertTrue(UpdatePhoneFrame.parse(offer(extra = ""","later":{"x":[1,2]}""")) is UpdatePhoneFrame.Offer)
        assertEquals(UpdatePhoneFrame.Cancel, UpdatePhoneFrame.parse("""{"t":"updCancel","v":1,"why":"x"}"""))
    }

    @Test
    fun anOutOfRangeSizeIsARefusalNotAMalformedFrame() {
        assertEquals(0L, (UpdatePhoneFrame.parse(offer(size = "0")) as UpdatePhoneFrame.Offer).offer.size)
        assertEquals(268_435_457L, (UpdatePhoneFrame.parse(offer(size = "268435457")) as UpdatePhoneFrame.Offer).offer.size)
        assertEquals(-1L, (UpdatePhoneFrame.parse(offer(size = "-1")) as UpdatePhoneFrame.Offer).offer.size)
    }

    @Test
    fun malformedKnownFramesAreMalformed() {
        val malformed = listOf(
            offer(sha256 = "A".repeat(64)),
            offer(sha256 = "a".repeat(63)),
            offer(versionName = ""),
            offer(versionName = "x".repeat(65)),
            offer(versionName = "1.0é"),
            offer(size = "1.0"),
            offer(size = "1e3"),
            offer(size = "\"12\""),
            """{"t":"updOffer","v":1,"versionName":"1.0.1","size":1,"sha256":"$sha"}""",
            """{"t":"updOffer","v":2,"versionCode":2,"versionName":"1.0.1","size":1,"sha256":"$sha"}""",
            """{"t":"updCancel","v":2}""",
            """{"t":"updCancel"}""",
            """{"t":"updCancel","v":"1"}""",
            """{"t":"updCancel","v":1.0}""",
            """{"t":"updCancel","v":1,"v":1}""",
            """{"t":"updHello","v":1,"tvId":"short","keyId":"$keyId","clientNonce":"$clientNonce"}""",
            """{"t":"updProof","v":1,"clientNonce":"$clientNonce","serverNonce":"$serverNonce","proof":"tooShort"}""",
            """[1]""",
            """{"t":1,"v":1}""",
            """{"v":1}""",
            "not json",
            """{"t":"updCancel","v":1} trailing""",
            """{"t":"updCancel","v":1,"pad":"${"x".repeat(16_400)}"}""",
        )
        for (text in malformed) assertEquals(text.take(80), UpdatePhoneFrame.Malformed, UpdatePhoneFrame.parse(text))
    }

    @Test
    fun unknownTypesAreUnknownWhateverTheirVersion() {
        assertEquals(UpdatePhoneFrame.Unknown("updLater"), UpdatePhoneFrame.parse("""{"t":"updLater","v":1}"""))
        assertEquals(UpdatePhoneFrame.Unknown("updLater"), UpdatePhoneFrame.parse("""{"t":"updLater","v":7}"""))
        assertEquals(UpdatePhoneFrame.Unknown("libHello"), UpdatePhoneFrame.parse("""{"t":"libHello","v":1}"""))
    }

    @Test
    fun theTvsOwnFrameTypesAreKnownButOutOfPlace() {
        assertEquals(UpdatePhoneFrame.OutOfPlace("updStatus"), UpdatePhoneFrame.parse("""{"t":"updStatus","v":1}"""))
        assertEquals(UpdatePhoneFrame.Malformed, UpdatePhoneFrame.parse("""{"t":"updAccept","v":2}"""))
    }

    @Test
    fun theTvFramesAreStrictJsonInFieldOrder() {
        assertEquals(
            """{"t":"updStatus","v":1,"versionCode":1240,"versionName":"1.0.1240","installAllowed":true,"busy":false}""",
            UpdateFrames.status(1240, "1.0.1240", installAllowed = true, busy = false),
        )
        assertEquals("""{"t":"updAccept","v":1}""", UpdateFrames.accept())
        assertEquals("""{"t":"updRefused","v":1,"reason":"install_blocked"}""", UpdateFrames.refused(UpdateRefusal.INSTALL_BLOCKED))
        assertEquals("""{"t":"updInstalling","v":1}""", UpdateFrames.installing())
        assertEquals("""{"t":"updConfirm","v":1}""", UpdateFrames.confirm())
        assertEquals("""{"t":"updFailed","v":1,"reason":"cancelled"}""", UpdateFrames.failed(UpdateFailure.CANCELLED))
        assertEquals("""{"t":"updDenied","v":1}""", UpdateFrames.denied())
        assertEquals(
            """{"t":"updReady","v":1,"serverNonce":"$serverNonce","proof":"p"}""",
            UpdateFrames.ready(serverNonce, "p"),
        )
        val challenge = StrictJson.objectOnly(
            UpdateFrames.challenge(tvId, keyId, clientNonce, serverNonce, "192.168.1.20", "192.168.1.30", 42421),
        )!!
        assertEquals(
            listOf("t", "v", "tvId", "keyId", "clientNonce", "serverNonce", "peerIp", "serverHost", "serverPort"),
            challenge.fields.keys.toList(),
        )
        assertEquals(StrictJsonValue.Num("42421"), challenge.fields["serverPort"])
    }

    @Test
    fun theWireEnumsAreTheContractsWords() {
        assertEquals(
            listOf("busy", "not_newer", "too_large", "storage", "not_open", "install_blocked"),
            UpdateRefusal.entries.map { it.wire },
        )
        assertEquals(
            listOf("hash", "parse", "package", "signature", "version", "storage", "timeout", "cancelled", "install"),
            UpdateFailure.entries.map { it.wire },
        )
    }

    private fun offer(
        versionName: String = "1.0.1244",
        size: String = "13631488",
        sha256: String = sha,
        extra: String = "",
    ): String =
        """{"t":"updOffer","v":1,"versionCode":1244,"versionName":"$versionName","size":$size,"sha256":"$sha256"$extra}"""
}
