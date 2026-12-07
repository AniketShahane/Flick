package com.flick.sender.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateProtocolTest {

    @Test
    fun proofsMatchTheContractFixtures() {
        assertEquals(
            "dZgT8hGb1xsalk3ZgL-3pkmMlVz3jvsRyzvVKK0bhI8",
            UpdateAuth.proof(Fixture.KEY, "client", Fixture.TV_ID, Fixture.KEY_ID, Fixture.CLIENT_NONCE, Fixture.SERVER_NONCE, Fixture.PEER_IP, Fixture.HOST, Fixture.PORT),
        )
        assertEquals(
            "JT4draTByt5sTmISiBeXkzcd4-77cpyRzaPOHW6qqPo",
            UpdateAuth.proof(Fixture.KEY, "server", Fixture.TV_ID, Fixture.KEY_ID, Fixture.CLIENT_NONCE, Fixture.SERVER_NONCE, Fixture.PEER_IP, Fixture.HOST, Fixture.PORT),
        )
    }

    @Test
    fun theTranscriptIsLengthPrefixedAndDomainSeparated() {
        val bytes = UpdateAuth.transcript("client", "a", "b", "c", "d", "e", "f", 7)
        assertEquals(listOf(0, 0, 0, 15), bytes.take(4).map { it.toInt() })
        assertEquals("Flick-Update-V1", String(bytes, 4, 15, Charsets.UTF_8))
        assertEquals(listOf(0, 0, 0, 6), bytes.drop(19).take(4).map { it.toInt() })
    }

    @Test
    fun aNonceIs22Base64UrlCharacters() {
        assertTrue(UpdateProtocol.idValue(UpdateProtocol.randomNonce()))
    }

    @Test
    fun phoneFramesAreExactlyTheContractShapes() {
        assertEquals(
            """{"t":"updHello","v":1,"tvId":"${Fixture.TV_ID}","keyId":"${Fixture.KEY_ID}","clientNonce":"${Fixture.CLIENT_NONCE}"}""",
            UpdateFrames.hello(Fixture.TV_ID, Fixture.KEY_ID, Fixture.CLIENT_NONCE),
        )
        assertEquals(
            """{"t":"updProof","v":1,"clientNonce":"c","serverNonce":"s","proof":"p"}""",
            UpdateFrames.proof("c", "s", "p"),
        )
        assertEquals(
            """{"t":"updOffer","v":1,"versionCode":1244,"versionName":"1.0.1244","size":13631488,"sha256":"${"a".repeat(64)}"}""",
            UpdateFrames.offer(CarriedTvManifest(1244, "1.0.1244", 13_631_488L, "a".repeat(64))),
        )
        assertEquals("""{"t":"updCancel","v":1}""", UpdateFrames.cancel())
    }

    @Test
    fun everyTvFrameParses() {
        assertEquals(
            TvUpdateFrame.Challenge(Fixture.TV_ID, Fixture.KEY_ID, Fixture.CLIENT_NONCE, Fixture.SERVER_NONCE, Fixture.PEER_IP, Fixture.HOST, Fixture.PORT),
            TvUpdateFrame.parse(Fixture.challenge()),
        )
        assertEquals(TvUpdateFrame.Ready(Fixture.SERVER_NONCE, Fixture.SERVER_PROOF), TvUpdateFrame.parse(Fixture.ready()))
        assertEquals(TvUpdateFrame.Denied, TvUpdateFrame.parse("""{"t":"updDenied","v":1}"""))
        assertEquals(
            TvUpdateFrame.Status(TvBuildStatus(1240, "1.0.1240", installAllowed = true, busy = false)),
            TvUpdateFrame.parse(Fixture.status(1240)),
        )
        assertEquals(TvUpdateFrame.Accept, TvUpdateFrame.parse("""{"t":"updAccept","v":1}"""))
        for (reason in UpdateRefusal.entries) {
            assertEquals(TvUpdateFrame.Refused(reason), TvUpdateFrame.parse("""{"t":"updRefused","v":1,"reason":"${reason.wire}"}"""))
        }
        assertEquals(TvUpdateFrame.Installing, TvUpdateFrame.parse("""{"t":"updInstalling","v":1}"""))
        assertEquals(TvUpdateFrame.Confirm, TvUpdateFrame.parse("""{"t":"updConfirm","v":1}"""))
        for (reason in UpdateFailure.entries) {
            assertEquals(TvUpdateFrame.Failed(reason), TvUpdateFrame.parse("""{"t":"updFailed","v":1,"reason":"${reason.wire}"}"""))
        }
    }

    @Test
    fun unknownFieldsAreIgnoredAndUnknownTypesAreReportedAsSuch() {
        assertEquals(TvUpdateFrame.Accept, TvUpdateFrame.parse("""{"t":"updAccept","v":1,"later":[1,2]}"""))
        assertEquals(TvUpdateFrame.Unknown("updLater"), TvUpdateFrame.parse("""{"t":"updLater","v":1}"""))
        assertEquals(TvUpdateFrame.Unknown("updLater"), TvUpdateFrame.parse("""{"t":"updLater","v":2}"""))
    }

    @Test
    fun malformedKnownFramesAreRejected() {
        val bad = listOf(
            """{"t":"updAccept","v":2}""",
            """{"t":"updAccept"}""",
            """{"t":"updAccept","v":1.0}""",
            """{"t":"updAccept","v":1,"v":1}""",
            """{"t":"updRefused","v":1,"reason":"later"}""",
            """{"t":"updFailed","v":1,"reason":"BUSY"}""",
            """{"t":"updFailed","v":1}""",
            """{"t":"updStatus","v":1,"versionCode":0,"versionName":"x","installAllowed":true,"busy":false}""",
            """{"t":"updStatus","v":1,"versionCode":12,"versionName":"","installAllowed":true,"busy":false}""",
            """{"t":"updStatus","v":1,"versionCode":12,"versionName":"${"x".repeat(65)}","installAllowed":true,"busy":false}""",
            """{"t":"updStatus","v":1,"versionCode":12,"versionName":"1.0é","installAllowed":true,"busy":false}""",
            """{"t":"updStatus","v":1,"versionCode":12,"versionName":"1","installAllowed":"true","busy":false}""",
            """{"t":"updStatus","v":1,"versionCode":12,"versionName":"1","installAllowed":true}""",
            """{"t":"updStatus","v":1,"versionCode":12.5,"versionName":"1","installAllowed":true,"busy":false}""",
            Fixture.challenge(peerIp = "fe80::1"),
            Fixture.challenge(port = 70_000),
            Fixture.challenge(serverNonce = "short"),
            """{"t":"updReady","v":1,"serverNonce":"${Fixture.SERVER_NONCE}","proof":"tooShort"}""",
            "[1]",
            "not json",
            """{"t":"updAccept","v":1} """ + "x",
        )
        for (text in bad) assertEquals(text, TvUpdateFrame.Malformed, TvUpdateFrame.parse(text))
    }

    @Test
    fun aFrameOver16KiBIsMalformed() {
        val text = """{"t":"updAccept","v":1,"pad":"${"x".repeat(16_384)}"}"""
        assertEquals(TvUpdateFrame.Malformed, TvUpdateFrame.parse(text))
    }

    @Test
    fun versionNamesArePrintableAscii() {
        assertTrue(UpdateProtocol.versionNameValue("1.0.1244"))
        assertTrue(UpdateProtocol.versionNameValue("~ !"))
        assertEquals(false, UpdateProtocol.versionNameValue("1.0\n"))
        assertNull(UpdateRefusal.of("Busy"))
    }
}
