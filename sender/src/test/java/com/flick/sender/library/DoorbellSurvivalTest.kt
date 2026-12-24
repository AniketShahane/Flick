package com.flick.sender.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.Socket
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong

/** The phone's doorbell staying up and saying why it dropped a knock (library contract §8.1, §13). */
class DoorbellSurvivalTest {

    private val key = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
    private val tvId = "EREREREREREREREREREREQ"
    private val keyId = "IiIiIiIiIiIiIiIiIiIiIg"
    private val phoneNonce = "MzMzMzMzMzMzMzMzMzMzMw"
    private val tvNonce = "RERERERERERERERERERERA"
    private val keys: (String, String) -> String? = { t, k -> key.takeIf { t == tvId && k == keyId } }

    // --- Self-check -------------------------------------------------------------

    private fun check(
        holds: Boolean = true,
        open: Boolean = true,
        ready: Boolean = true,
        running: Boolean = true,
        bound: Boolean = true,
    ) = ReadySelfCheck.action(holds, open, ready, running, bound)

    @Test fun theSelfCheckPutsBackOnlyWhatIsMissing() {
        assertEquals(ReadySelfCheck.Action.NONE, check())
        assertEquals(ReadySelfCheck.Action.OFF, check(holds = false))
        assertEquals(ReadySelfCheck.Action.OFF, check(holds = false, open = false, running = false))
        // A process that died: nothing believes the window open.
        assertEquals(ReadySelfCheck.Action.OPEN, check(open = false, ready = false, running = false, bound = false))
        assertEquals(ReadySelfCheck.Action.MODE, check(ready = false))
        assertEquals(ReadySelfCheck.Action.RESTART, check(running = false))
        assertEquals(ReadySelfCheck.Action.RESTART, check(running = false, bound = false))
        assertEquals(ReadySelfCheck.Action.REBIND, check(bound = false))
    }

    @Test fun theSelfCheckRunsAboutEveryQuarterHour() {
        assertEquals(15L * 60 * 1000, ReadyCheckReceiver.INTERVAL_MS)
    }

    // --- Settings status --------------------------------------------------------

    private fun status(
        library: Boolean = true,
        paired: Boolean = true,
        media: Boolean = true,
        battery: Boolean = true,
        restricted: Boolean = false,
        stopped: Boolean = false,
    ) = TvWakeStatusPolicy.status(library, paired, media, battery, restricted, stopped)

    @Test fun settingsNamesTheFirstThingToFix() {
        assertEquals(TvWakeStatus.READY, status())
        assertEquals(
            TvWakeStatus.LIBRARY_OFF,
            status(library = false, paired = false, media = false, battery = false, restricted = true, stopped = true),
        )
        assertEquals(TvWakeStatus.NO_TV, status(paired = false, media = false, battery = false))
        assertEquals(TvWakeStatus.MEDIA_ACCESS, status(media = false, battery = false, restricted = true))
        assertEquals(TvWakeStatus.BATTERY, status(battery = false, restricted = true, stopped = true))
        assertEquals(TvWakeStatus.RESTRICTED, status(restricted = true, stopped = true))
        assertEquals(TvWakeStatus.STOPPED, status(stopped = true))
    }

    // --- Listener journal -------------------------------------------------------

    private class Recorder {
        val lines: MutableList<String> = Collections.synchronizedList(mutableListOf<String>())
        val journal: (String, List<Pair<String, Any?>>) -> Unit = { event, fields ->
            lines += (listOf(event) + fields.map { "${it.first}=${it.second}" }).joinToString(" ")
        }

        fun await(prefix: String): String {
            val deadline = System.currentTimeMillis() + 3_000
            while (System.currentTimeMillis() < deadline) {
                synchronized(lines) { lines.firstOrNull { it.startsWith(prefix) } }?.let { return it }
                Thread.sleep(10)
            }
            error("no line starting $prefix in $lines")
        }
    }

    private fun bell(
        recorder: Recorder,
        now: AtomicLong = AtomicLong(0),
        allowed: Boolean = true,
        onAdmitted: () -> Unit = {},
        replyFor: (String, String) -> KnockReply = { _, _ -> KnockReply.CONNECT },
        onKnock: () -> Unit = {},
    ) = TvDoorbell(
        keyFor = keys,
        onKnock = { _, _, _, _ -> onKnock() },
        nowMs = { now.get() },
        peerAllowed = { allowed && it == "127.0.0.1" },
        nonce = { phoneNonce },
        log = {},
        replyFor = replyFor,
        pause = {},
        onAdmitted = onAdmitted,
        journal = recorder.journal,
    )

    @Test fun theListenerJournalsItsLifecycleWithThePortOnly() {
        val recorder = Recorder()
        val doorbell = bell(recorder)
        val port = doorbell.bind(InetAddress.getByName("127.0.0.1"))!!
        doorbell.shutdown()
        assertEquals("doorbell_listener state=bound port=$port", recorder.lines[0])
        assertEquals("doorbell_listener state=closed", recorder.lines[1])
        assertTrue(recorder.lines.none { it.contains("127.0.0.1") })
    }

    @Test fun aPeerThatIsNotPrivateIsJournaled() {
        val recorder = Recorder()
        val doorbell = bell(recorder, allowed = false)
        val port = doorbell.bind(InetAddress.getByName("127.0.0.1"))!!
        try {
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 3_000
                assertNull(KnockProtocol.readLine(socket.getInputStream()))
            }
            assertTrue(recorder.await("doorbell_drop").startsWith("doorbell_drop reason=peer"))
        } finally {
            doorbell.shutdown()
        }
    }

    @Test fun aHangUpBeforeTheKnockLineIsJournaled() {
        val recorder = Recorder()
        val doorbell = bell(recorder)
        val port = doorbell.bind(InetAddress.getByName("127.0.0.1"))!!
        try {
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 3_000
                assertTrue(KnockProtocol.readLine(socket.getInputStream()) != null)
                socket.shutdownOutput()
                assertNull(KnockProtocol.readLine(socket.getInputStream()))
            }
            assertTrue(recorder.await("doorbell_drop").startsWith("doorbell_drop reason=hangup"))
        } finally {
            doorbell.shutdown()
        }
    }

    @Test fun theWakeIsTakenBeforeTheHelloIsWritten() {
        val recorder = Recorder()
        val admitted = AtomicLong(0)
        val doorbell = bell(recorder, onAdmitted = { admitted.incrementAndGet() })
        val port = doorbell.bind(InetAddress.getByName("127.0.0.1"))!!
        try {
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 3_000
                assertTrue(KnockProtocol.readLine(socket.getInputStream()) != null)
                assertEquals(1L, admitted.get())
            }
        } finally {
            doorbell.shutdown()
        }
    }

    @Test fun aValidKnockPastTheDeadlineIsJournaledNotAnswered() {
        val recorder = Recorder()
        val now = AtomicLong(0)
        var knocked = false
        val doorbell = bell(
            recorder,
            now = now,
            replyFor = { _, _ ->
                now.set(KnockProtocol.DEADLINE_MS)
                KnockReply.CONNECT
            },
            onKnock = { knocked = true },
        )
        val port = doorbell.bind(InetAddress.getByName("127.0.0.1"))!!
        try {
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 3_000
                val input = socket.getInputStream()
                assertTrue(KnockProtocol.readLine(input) != null)
                val proof = KnockProtocol.proof(key, tvId, keyId, phoneNonce, tvNonce, "127.0.0.1", port)
                val knock = """{"t":"knock","v":1,"tvId":"$tvId","keyId":"$keyId","phoneNonce":"$phoneNonce","tvNonce":"$tvNonce","proof":"$proof"}"""
                socket.getOutputStream().write((knock + "\n").toByteArray())
                assertNull(KnockProtocol.readLine(input))
            }
            assertEquals("doorbell_drop reason=late ms=${KnockProtocol.DEADLINE_MS}", recorder.await("doorbell_drop"))
            assertTrue(!knocked)
        } finally {
            doorbell.shutdown()
        }
    }

    @Test fun rateRefusalsAreJournaled() {
        val recorder = Recorder()
        val doorbell = bell(recorder)
        val port = doorbell.bind(InetAddress.getByName("127.0.0.1"))!!
        try {
            repeat(2) {
                Socket("127.0.0.1", port).use { socket ->
                    socket.soTimeout = 3_000
                    socket.shutdownOutput()
                    while (KnockProtocol.readLine(socket.getInputStream()) != null) Unit
                }
            }
            assertEquals("doorbell_refused reason=rate", recorder.await("doorbell_refused"))
        } finally {
            doorbell.shutdown()
        }
    }
}
