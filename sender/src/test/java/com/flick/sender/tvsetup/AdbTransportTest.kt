package com.flick.sender.tvsetup

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AdbTransportTest {

    /** The device end of one connection: plain TCP, with the fake TLS keeping the same streams. */
    private class Device(private val socket: Socket) {
        val input = DataInputStream(socket.getInputStream())
        val output: OutputStream = socket.getOutputStream()

        /** Ends the device's side, so the client's next read meets the end of the stream. */
        fun hangUp() = socket.shutdownOutput()

        fun read(): AdbWire.Message {
            val header = ByteArray(24).also { input.readFully(it) }
            val b = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val command = b.getInt()
            val arg0 = b.getInt()
            val arg1 = b.getInt()
            val length = b.getInt()
            val checksum = b.getInt()
            assertEquals(command.inv(), b.getInt())
            val payload = ByteArray(length).also { input.readFully(it) }
            assertEquals(payload.sumOf { it.toInt() and 0xff }, checksum)
            return AdbWire.Message(command, arg0, arg1, payload)
        }

        fun expect(command: Int): AdbWire.Message = read().also { assertEquals(name(command), name(it.command)) }

        fun send(command: Int, arg0: Int, arg1: Int, data: ByteArray = ByteArray(0)) =
            AdbWire.write(output, command, arg0, arg1, data)

        /** CNXN, STLS both ways, then the device's CNXN as if over TLS. */
        fun handshake(deviceMaxPayload: Int = AdbWire.MAX_PAYLOAD) {
            val cnxn = expect(AdbWire.CNXN)
            assertEquals(AdbWire.VERSION, cnxn.arg0)
            assertEquals(1024 * 1024, cnxn.arg1)
            assertTrue(String(cnxn.payload, Charsets.US_ASCII).startsWith("host::"))
            send(AdbWire.STLS, AdbWire.STLS_VERSION, 0)
            val stls = expect(AdbWire.STLS)
            assertEquals(0x01000000, stls.arg0)
            send(AdbWire.CNXN, AdbWire.VERSION, deviceMaxPayload, "device::features=cmd".toByteArray())
        }

        /** Accepts an OPEN for [service], answering with [remoteId]; returns the client's local id. */
        fun acceptOpen(service: String, remoteId: Int = 77): Int {
            val open = expect(AdbWire.OPEN)
            assertEquals(0, open.arg1)
            assertEquals("exec:$service\u0000", String(open.payload, Charsets.UTF_8))
            send(AdbWire.OKAY, remoteId, open.arg0)
            return open.arg0
        }

        /** Writes [data] to the client like adbd: one WRTE at a time, each waiting for its OKAY. */
        fun writeOutput(local: Int, remote: Int, data: ByteArray, chunk: Int) {
            var offset = 0
            while (offset < data.size) {
                val n = minOf(chunk, data.size - offset)
                send(AdbWire.WRTE, remote, local, data.copyOfRange(offset, offset + n))
                val ack = expect(AdbWire.OKAY)
                assertEquals(local, ack.arg0)
                assertEquals(remote, ack.arg1)
                offset += n
            }
        }

        fun closeStream(local: Int, remote: Int) {
            send(AdbWire.CLSE, remote, local)
            val back = expect(AdbWire.CLSE)
            assertEquals(local, back.arg0)
            assertEquals(remote, back.arg1)
        }
    }

    private fun <T> withDevice(device: (Device) -> Unit, client: (AdbEndpoint, (AdbEndpoint) -> Socket) -> T): T =
        LoopbackServer { socket -> Device(socket).let { d -> device(d); drainToEof(d.input) } }.use { server ->
            val result = client(server.endpoint, server.connector())
            server.finish()
            result
        }

    private fun <T> session(device: (Device) -> Unit, block: (AdbShell) -> T): T =
        withDevice(device) { endpoint, connector ->
            AdbConnector.connect(endpoint, testIdentity, FakeTls(), connector).use(block)
        }

    @Test fun execCollectsOutputSplitAcrossManyWrites() {
        val expected = (1..300).joinToString("") { "line $it\n" }
        val out = session({ d ->
            d.handshake()
            val local = d.acceptOpen("echo")
            d.writeOutput(local, 77, expected.toByteArray(), chunk = 7)
            d.closeStream(local, 77)
        }) { it.exec("echo") }
        assertEquals(expected, out)
    }

    @Test fun outputOverTheLimitIsCutButTheStreamStillCompletes() {
        val out = session({ d ->
            d.handshake()
            val local = d.acceptOpen("big")
            d.writeOutput(local, 77, ByteArray(100_000) { 'a'.code.toByte() }, chunk = 4096)
            d.closeStream(local, 77)
            // The connection is still in step: a second command works.
            val next = d.acceptOpen("again", remoteId = 78)
            assertTrue(next != local)
            d.writeOutput(next, 78, "ok".toByteArray(), chunk = 10)
            d.closeStream(next, 78)
        }) { shell ->
            assertEquals("a".repeat(10), shell.exec("big", limitBytes = 10))
            shell.exec("again")
        }
        assertEquals("ok", out)
    }

    @Test fun execWithInputStreamsEveryByteUnderFlowControl() {
        val apk = ByteArray(50_000) { (it * 31 + 7).toByte() }
        val progress = mutableListOf<Long>()
        val out = session({ d ->
            d.handshake(deviceMaxPayload = 4096)
            val local = d.acceptOpen("cmd package install -r -S 50000")
            val received = java.io.ByteArrayOutputStream()
            var chunks = 0
            while (received.size() < apk.size) {
                val m = d.read()
                if (m.command == AdbWire.OKAY) continue // the client acknowledging our output
                assertEquals("WRTE", name(m.command))
                assertEquals(local, m.arg0)
                assertEquals(77, m.arg1)
                assertTrue(m.payload.size in 1..4096)
                received.write(m.payload)
                chunks++
                // Nothing more may arrive until this WRTE is acknowledged.
                Thread.sleep(5)
                assertEquals(0, d.input.available())
                if (chunks == 3) d.send(AdbWire.WRTE, 77, local, "Streaming...".toByteArray())
                if (chunks == 4) d.send(AdbWire.OKAY, 5, 999) // a stray for another stream
                d.send(AdbWire.OKAY, 77, local)
            }
            assertArrayEquals(apk, received.toByteArray())
            d.writeOutput(local, 77, "Success\n".toByteArray(), chunk = 100)
            d.closeStream(local, 77)
        }) { shell ->
            shell.execWithInput("cmd package install -r -S 50000", ByteArrayInputStream(apk), apk.size.toLong()) {
                progress += it
            }
        }
        assertEquals("Streaming...Success\n", out)
        assertEquals(apk.size.toLong(), progress.last())
        assertEquals(progress.sorted(), progress)
        assertEquals(13, progress.size)
    }

    @Test fun execWithInputStopsSendingWhenTheDeviceClosesEarly() {
        val out = session({ d ->
            d.handshake(deviceMaxPayload = 1000)
            val local = d.acceptOpen("cmd package install -r -S 10000")
            d.expect(AdbWire.WRTE)
            d.send(AdbWire.WRTE, 77, local, "Failure [INSTALL_FAILED_INVALID_APK]\n".toByteArray())
            assertEquals("OKAY", name(d.read().command))
            d.closeStream(local, 77)
        }) { shell ->
            shell.execWithInput("cmd package install -r -S 10000", ByteArrayInputStream(ByteArray(10_000)), 10_000) {}
        }
        assertEquals("Failure [INSTALL_FAILED_INVALID_APK]\n", out)
    }

    @Test fun aSourceShorterThanItsSizeFails() {
        session({ d ->
            d.handshake()
            d.acceptOpen("cat")
        }) { shell ->
            expectIo { shell.execWithInput("cat", ByteArrayInputStream(ByteArray(10)), 20) {} }
            expectIo { shell.exec("anything") }
        }
    }

    @Test fun refusedOpenIsAnIoException() {
        session({ d ->
            d.handshake()
            val open = d.expect(AdbWire.OPEN)
            d.send(AdbWire.CLSE, 0, open.arg0)
        }) { shell ->
            try {
                shell.exec("nope")
                fail("expected refusal")
            } catch (_: AdbStreamRefusedException) {
            }
        }
    }

    @Test fun authInsteadOfStlsIsAnotherPortNotARefusal() {
        withDevice({ d ->
            d.expect(AdbWire.CNXN)
            d.send(AdbWire.AUTH, 1, 0, ByteArray(20))
        }) { endpoint, connector ->
            try {
                AdbConnector.connect(endpoint, testIdentity, FakeTls(), connector)
                fail("expected IOException")
            } catch (e: IOException) {
                // adbd's plain port asks for a key before any was offered; setup moves on to the next port.
                assertFalse(e is AdbNotPairedException)
            }
        }
    }

    @Test fun aPortThatClosesBeforeAnsweringHungUp() {
        withDevice({ d ->
            d.expect(AdbWire.CNXN)
            d.hangUp()
        }) { endpoint, connector ->
            try {
                AdbConnector.connect(endpoint, testIdentity, FakeTls(), connector)
                fail("expected AdbHungUpException")
            } catch (_: AdbHungUpException) {
            }
        }
    }

    @Test fun aConnectionLostAfterStlsIsTheRightPortBreaking() {
        withDevice({ d ->
            d.expect(AdbWire.CNXN)
            d.send(AdbWire.STLS, AdbWire.STLS_VERSION, 0)
            d.expect(AdbWire.STLS)
            // The fake TLS passes bytes through, so the client's first read after it meets the end.
            d.hangUp()
        }) { endpoint, connector ->
            try {
                AdbConnector.connect(endpoint, testIdentity, FakeTls(), connector)
                fail("expected AdbWirelessPortException")
            } catch (_: AdbWirelessPortException) {
            }
        }
    }

    @Test fun aRejectedHandshakeMeansNotPaired() {
        withDevice({ d ->
            d.expect(AdbWire.CNXN)
            d.send(AdbWire.STLS, AdbWire.STLS_VERSION, 0)
            d.expect(AdbWire.STLS)
        }) { endpoint, connector ->
            try {
                AdbConnector.connect(endpoint, testIdentity, { _, _ -> throw SSLHandshakeException("unknown ca") }, connector)
                fail("expected AdbNotPairedException")
            } catch (_: AdbNotPairedException) {
            }
        }
    }

    @Test fun anAlertOnTheFirstReadMeansNotPaired() {
        val alerting = AdbTls { socket, _ ->
            object : AdbTlsConnection {
                override val input: InputStream = object : InputStream() {
                    override fun read(): Int = throw SSLException("certificate_unknown")
                    override fun read(b: ByteArray, off: Int, len: Int): Int = throw SSLException("certificate_unknown")
                }
                override val output: OutputStream = socket.getOutputStream()
                override fun exportKeyingMaterial(label: String, length: Int) = ByteArray(length)
                override fun close() = socket.close()
            }
        }
        withDevice({ d ->
            d.expect(AdbWire.CNXN)
            d.send(AdbWire.STLS, AdbWire.STLS_VERSION, 0)
            d.expect(AdbWire.STLS)
        }) { endpoint, connector ->
            try {
                AdbConnector.connect(endpoint, testIdentity, alerting, connector)
                fail("expected AdbNotPairedException")
            } catch (_: AdbNotPairedException) {
            }
        }
    }

    @Test fun badMagicIsAnIoException() {
        withDevice({ d ->
            d.expect(AdbWire.CNXN)
            val header = AdbWire.header(AdbWire.STLS, AdbWire.STLS_VERSION, 0, ByteArray(0), 0, 0)
            header[20] = 0
            d.output.write(header)
            d.output.flush()
        }) { endpoint, connector -> expectPlainIo { AdbConnector.connect(endpoint, testIdentity, FakeTls(), connector) } }
    }

    @Test fun anOversizedLengthIsRefusedBeforeAllocating() {
        withDevice({ d ->
            d.expect(AdbWire.CNXN)
            d.output.write(rawHeader(AdbWire.STLS, length = 2 * 1024 * 1024))
            d.output.flush()
        }) { endpoint, connector -> expectPlainIo { AdbConnector.connect(endpoint, testIdentity, FakeTls(), connector) } }
        withDevice({ d ->
            d.expect(AdbWire.CNXN)
            d.output.write(rawHeader(AdbWire.STLS, length = -5))
            d.output.flush()
        }) { endpoint, connector -> expectPlainIo { AdbConnector.connect(endpoint, testIdentity, FakeTls(), connector) } }
    }

    @Test fun aWriteOverTheNegotiatedPayloadIsAnIoException() {
        session({ d ->
            d.handshake(deviceMaxPayload = 4096)
            val local = d.acceptOpen("x")
            d.output.write(rawHeader(AdbWire.WRTE, 77, local, length = 4097))
            d.output.flush()
        }) { shell -> expectIo { shell.exec("x") } }
    }

    @Test fun strayMessagesForOtherStreamsAreIgnored() {
        val out = session({ d ->
            d.handshake()
            val local = d.acceptOpen("id")
            d.send(AdbWire.WRTE, 50, local + 100, "not yours".toByteArray())
            d.send(AdbWire.OPEN, 51, 0, "reverse:x\u0000".toByteArray())
            val refused = d.expect(AdbWire.CLSE)
            assertEquals(0, refused.arg0)
            assertEquals(51, refused.arg1)
            d.writeOutput(local, 77, "uid=2000(shell)".toByteArray(), chunk = 64)
            d.closeStream(local, 77)
        }) { it.exec("id") }
        assertEquals("uid=2000(shell)", out)
    }

    private fun <T> limitedSession(limits: AdbShellLimits, device: (Device) -> Unit, block: (AdbShell) -> T): T =
        withDevice(device) { endpoint, connector ->
            AdbConnector.connect(endpoint, testIdentity, FakeTls(), limits, connector).use(block)
        }

    /** Sends WRTE after WRTE until the client hangs up; returns how many bytes it acknowledged. */
    private fun Device.flood(local: Int, chunk: Int): Long {
        var acknowledged = 0L
        try {
            while (true) {
                send(AdbWire.WRTE, 77, local, ByteArray(chunk))
                expect(AdbWire.OKAY)
                acknowledged += chunk
            }
        } catch (_: IOException) {
        }
        return acknowledged
    }

    @Test fun endlessOutputIsCutOffAtTheCap() {
        var acknowledged = 0L
        limitedSession(AdbShellLimits(maxStreamBytes = 10_000L), { d ->
            d.handshake()
            val local = d.acceptOpen("yes")
            acknowledged = d.flood(local, chunk = 1000)
        }) { shell ->
            expectIo { shell.exec("yes") }
            expectIo { shell.exec("id") }
        }
        assertEquals(10_000L, acknowledged)
    }

    @Test fun aCommandThatNeverEndsHitsItsDeadline() {
        val started = System.nanoTime()
        limitedSession(AdbShellLimits(execDeadlineMs = 300L), { d ->
            d.handshake()
            val local = d.acceptOpen("slow")
            // Each message arrives well inside the read timeout, so only the deadline can end it.
            try {
                while (true) {
                    d.send(AdbWire.WRTE, 77, local, ByteArray(1))
                    d.expect(AdbWire.OKAY)
                    Thread.sleep(50)
                }
            } catch (_: IOException) {
            }
        }) { shell ->
            expectIo { shell.exec("slow") }
        }
        assertTrue((System.nanoTime() - started) / 1_000_000L < 5_000L)
    }

    @Test fun closeIsIdempotentAndEndsTheShell() {
        session({ d -> d.handshake() }) { shell ->
            shell.close()
            shell.close()
            expectIo { shell.exec("id") }
        }
    }

    @Test fun commandsCannotSmuggleANul() {
        session({ d -> d.handshake() }) { shell ->
            try {
                shell.exec("id\u0000; reboot")
                fail("accepted a NUL")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test fun headersCarryTheChecksumAndMagic() {
        val data = byteArrayOf(1, 2, -1)
        val b = ByteBuffer.wrap(AdbWire.header(AdbWire.WRTE, 3, 4, data, 0, 3)).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(AdbWire.WRTE, b.getInt())
        assertEquals(3, b.getInt())
        assertEquals(4, b.getInt())
        assertEquals(3, b.getInt())
        assertEquals(1 + 2 + 255, b.getInt())
        assertEquals(AdbWire.WRTE xor -1, b.getInt())
    }

    private fun rawHeader(command: Int, arg0: Int = 0, arg1: Int = 0, length: Int): ByteArray =
        ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(command).putInt(arg0).putInt(arg1).putInt(length).putInt(0).putInt(command.inv()).array()

    private fun expectIo(block: () -> Unit) {
        try {
            block()
            fail("expected IOException")
        } catch (_: IOException) {
        }
    }

    private fun expectPlainIo(block: () -> Unit) {
        try {
            block()
            fail("expected IOException")
        } catch (e: AdbNotPairedException) {
            fail("not a pairing problem")
        } catch (_: IOException) {
        }
    }

    companion object {
        fun name(command: Int): String =
            String(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(command).array(), Charsets.US_ASCII)
    }
}
