package com.flick.receiver.logs

import org.junit.Assert.assertEquals
import org.junit.Test

class LogsHandshakeTest {

    private val key = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
    private val tvId = "dHYtaWQtMDAwMDAwMDAwMA"
    private val keyId = "a2V5LWlkLTAwMDAwMDAwMA"
    private val clientNonce = "Y2xpZW50LW5vbmNlLTAwMA"
    private val serverNonce = "c2VydmVyLW5vbmNlLTAwMA"
    private val clientProof = "TzQ8l8nXxgzMalXf0LnU2mTfXZUBZa-LQwOtuOrX7SU"
    private val serverProof = "Qlvd3MqWHv6tzmXNBuOrbaUDBwQA6ZM0ViXPfZbu1sI"
    private val updateClientProof = "dZgT8hGb1xsalk3ZgL-3pkmMlVz3jvsRyzvVKK0bhI8"
    private val wrongProof = "A".repeat(43)

    private fun machine(findKey: (String, String) -> String? = { t, k -> if (t == tvId && k == keyId) key else null }) =
        LogsHandshake(tvId, "192.168.1.20", "192.168.1.30", 42421, findKey) { serverNonce }

    private val hello = LogsPhoneFrame.Hello(tvId, keyId, clientNonce)

    @Test
    fun theFixtureHandshakeAuthenticatesWithTheServerProof() {
        val m = machine()
        val reply = m.onFrame(hello) as LogsHandshake.Step.Reply
        assertEquals(
            LogsFrames.challenge(tvId, keyId, clientNonce, serverNonce, "192.168.1.20", "192.168.1.30", 42421),
            reply.frame,
        )
        val step = m.onFrame(LogsPhoneFrame.Proof(clientNonce, serverNonce, clientProof))
        assertEquals(LogsHandshake.Step.Authenticated(keyId, LogsFrames.ready(serverNonce, serverProof)), step)
    }

    @Test
    fun anUpdateChannelProofIsDenied() {
        val m = machine()
        m.onFrame(hello)
        assertEquals(LogsHandshake.Step.Deny, m.onFrame(LogsPhoneFrame.Proof(clientNonce, serverNonce, updateClientProof)))
    }

    @Test
    fun anUnknownPairingOrTvIsDenied() {
        assertEquals(LogsHandshake.Step.Deny, machine { _, _ -> null }.onFrame(hello))
        assertEquals(LogsHandshake.Step.Deny, machine().onFrame(LogsPhoneFrame.Hello(keyId, keyId, clientNonce)))
    }

    @Test
    fun aWrongProofIsDeniedAndTheChallengeIsSpent() {
        val m = machine()
        m.onFrame(hello)
        assertEquals(LogsHandshake.Step.Deny, m.onFrame(LogsPhoneFrame.Proof(clientNonce, serverNonce, wrongProof)))
        assertEquals(LogsHandshake.Step.Violation, m.onFrame(LogsPhoneFrame.Proof(clientNonce, serverNonce, clientProof)))
    }

    @Test
    fun mismatchedEchoesAreDenied() {
        val m = machine()
        m.onFrame(hello)
        assertEquals(LogsHandshake.Step.Deny, m.onFrame(LogsPhoneFrame.Proof(serverNonce, serverNonce, clientProof)))
        val n = machine()
        n.onFrame(hello)
        assertEquals(LogsHandshake.Step.Deny, n.onFrame(LogsPhoneFrame.Proof(clientNonce, clientNonce, clientProof)))
    }

    @Test
    fun aProofBeforeAHelloOrASecondHelloIsDenied() {
        assertEquals(LogsHandshake.Step.Deny, machine().onFrame(LogsPhoneFrame.Proof(clientNonce, serverNonce, clientProof)))
        val m = machine()
        m.onFrame(hello)
        assertEquals(LogsHandshake.Step.Deny, m.onFrame(hello))
    }

    @Test
    fun aRequestOrMalformedOrOutOfPlaceFrameBeforeAuthenticationIsAViolation() {
        assertEquals(LogsHandshake.Step.Violation, machine().onFrame(LogsPhoneFrame.Request))
        assertEquals(LogsHandshake.Step.Violation, machine().onFrame(LogsPhoneFrame.Malformed))
        assertEquals(LogsHandshake.Step.Violation, machine().onFrame(LogsPhoneFrame.OutOfPlace("logReady")))
    }

    @Test
    fun theThirdUnknownFrameBeforeAuthenticationCloses() {
        val m = machine()
        assertEquals(LogsHandshake.Step.Ignore, m.onFrame(LogsPhoneFrame.Unknown("a")))
        assertEquals(LogsHandshake.Step.Ignore, m.onFrame(LogsPhoneFrame.Unknown("b")))
        assertEquals(LogsHandshake.Step.Violation, m.onFrame(LogsPhoneFrame.Unknown("c")))
    }

    @Test
    fun nothingIsAcceptedOnceTheHandshakeHasEnded() {
        val m = machine()
        m.onFrame(hello)
        m.onFrame(LogsPhoneFrame.Proof(clientNonce, serverNonce, clientProof))
        assertEquals(LogsHandshake.Step.Violation, m.onFrame(hello))
    }
}
