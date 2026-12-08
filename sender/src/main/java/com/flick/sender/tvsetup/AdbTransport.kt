package com.flick.sender.tvsetup

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException

/** adb's wire format (adb/protocol.txt): a 24-byte little-endian header, then the payload. */
internal object AdbWire {
    const val CNXN = 0x4e584e43
    const val AUTH = 0x48545541
    const val OPEN = 0x4e45504f
    const val OKAY = 0x59414b4f
    const val CLSE = 0x45534c43
    const val WRTE = 0x45545257
    const val STLS = 0x534c5453

    const val HEADER_SIZE = 24
    const val VERSION = 0x01000001
    const val STLS_VERSION = 0x01000000
    const val MAX_PAYLOAD = 1024 * 1024

    class Message(val command: Int, val arg0: Int, val arg1: Int, val payload: ByteArray)

    fun header(command: Int, arg0: Int, arg1: Int, data: ByteArray, offset: Int, length: Int): ByteArray {
        var checksum = 0
        for (i in offset until offset + length) checksum += data[i].toInt() and 0xff
        return ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(command).putInt(arg0).putInt(arg1).putInt(length).putInt(checksum).putInt(command.inv())
            .array()
    }

    fun write(
        output: OutputStream,
        command: Int,
        arg0: Int,
        arg1: Int,
        data: ByteArray = EMPTY,
        offset: Int = 0,
        length: Int = data.size,
    ) {
        // One write per message: over TLS each write becomes its own record.
        val message = header(command, arg0, arg1, data, offset, length).copyOf(HEADER_SIZE + length)
        data.copyInto(message, HEADER_SIZE, offset, offset + length)
        output.write(message)
        output.flush()
    }

    /** Reads one message, refusing a bad magic or a payload over [maxPayload] before allocating. */
    fun read(input: DataInputStream, maxPayload: Int): Message {
        val header = ByteArray(HEADER_SIZE)
        input.readFully(header)
        val b = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val command = b.getInt()
        val arg0 = b.getInt()
        val arg1 = b.getInt()
        val length = b.getInt()
        b.getInt() // Checksum: unchecked, as adbd itself skips it from version 0x01000001.
        val magic = b.getInt()
        if (magic != command.inv()) throw IOException("adb: bad magic")
        if (length < 0 || length > minOf(maxPayload, MAX_PAYLOAD)) throw IOException("adb: payload too large")
        val payload = if (length == 0) EMPTY else ByteArray(length).also { input.readFully(it) }
        return Message(command, arg0, arg1, payload)
    }

    val EMPTY = ByteArray(0)
}

/** How long an adb connection waits for the device, per message and per command. */
internal data class AdbShellLimits(
    /** Long enough for the TV to verify and optimise an APK before `cmd package install` answers. */
    val readTimeoutMs: Int = 180_000,
    val execDeadlineMs: Long = 60_000L,
    val inputDeadlineMs: Long = 10 * 60_000L,
    /** Bytes one command may send back in all; [LimitedBuffer] keeps less, this ends a flood. */
    val maxStreamBytes: Long = 1024L * 1024L,
)

/** Opens adb-over-TLS connections to a TV that has already paired the identity. */
object AdbConnector {
    const val CONNECT_TIMEOUT_MS = 10_000

    /** Until the device's CNXN arrives over TLS. */
    const val HANDSHAKE_TIMEOUT_MS = 15_000

    /**
     * For adbd's first answer. Setup tries every open port on the TV, and a port that is not
     * adbd's mostly says nothing at all; adbd itself answers at once.
     */
    const val FIRST_REPLY_TIMEOUT_MS = 3_000

    // adbd changes behaviour only for host features it shares; none of these alter the plain
    // exec: stream flow control used here (delayed_ack, which would, is deliberately absent).
    internal const val BANNER = "host::features=shell_v2,cmd,stat_v2,ls_v2,fixed_push_mkdir,apex,abb,abb_exec"

    /** Connects as [identity]; throws [AdbNotPairedException] when the TV does not know it. Blocking. */
    @Throws(IOException::class)
    fun connect(
        endpoint: AdbEndpoint,
        identity: AdbIdentity,
        tls: AdbTls,
        connect: (AdbEndpoint) -> Socket = { openAdbSocket(it, CONNECT_TIMEOUT_MS, HANDSHAKE_TIMEOUT_MS) },
    ): AdbShell = connect(endpoint, identity, tls, AdbShellLimits(), connect)

    internal fun connect(
        endpoint: AdbEndpoint,
        identity: AdbIdentity,
        tls: AdbTls,
        limits: AdbShellLimits,
        connect: (AdbEndpoint) -> Socket,
    ): AdbShell {
        val socket = connect(endpoint)
        var connection: AdbTlsConnection? = null
        try {
            // Unbuffered until TLS takes over the socket, so no TLS byte is consumed here.
            val rawIn = DataInputStream(socket.getInputStream())
            val rawOut = socket.getOutputStream()
            val banner = BANNER.toByteArray(Charsets.US_ASCII)
            val handshakeTimeout = socket.soTimeout
            val first = try {
                AdbWire.write(rawOut, AdbWire.CNXN, AdbWire.VERSION, AdbWire.MAX_PAYLOAD, banner)
                if (handshakeTimeout == 0 || handshakeTimeout > FIRST_REPLY_TIMEOUT_MS) socket.soTimeout = FIRST_REPLY_TIMEOUT_MS
                AdbWire.read(rawIn, AdbWire.MAX_PAYLOAD)
            } catch (e: EOFException) {
                throw AdbHungUpException("adb: closed before answering", e)
            } catch (e: SocketException) {
                throw AdbHungUpException("adb: closed before answering", e)
            }
            socket.soTimeout = handshakeTimeout
            when (first.command) {
                AdbWire.STLS -> Unit
                // adbd's plain port (5555 on many TVs): no key was offered, so nothing was refused.
                AdbWire.AUTH -> throw IOException("adb: plain adb port, not Wireless debugging")
                else -> throw IOException("adb: expected STLS")
            }
            // From here the port has shown itself to be adbd's Wireless debugging port.
            try {
                AdbWire.write(rawOut, AdbWire.STLS, AdbWire.STLS_VERSION, 0)

                // adbd rejects an unknown certificate with a TLS alert; under TLS 1.3 that alert can
                // arrive after the client's handshake completed, on the first read.
                val tlsConnection = try {
                    tls.upgrade(socket, identity)
                } catch (e: SSLException) {
                    throw AdbNotPairedException("adb: TLS refused")
                }
                connection = tlsConnection
                val input = DataInputStream(tlsConnection.input)
                val cnxn = try {
                    AdbWire.read(input, AdbWire.MAX_PAYLOAD)
                } catch (e: SSLException) {
                    throw AdbNotPairedException("adb: TLS refused")
                }
                when (cnxn.command) {
                    AdbWire.CNXN -> Unit
                    AdbWire.AUTH -> throw AdbNotPairedException("adb: device asked for key auth")
                    else -> throw IOException("adb: expected CNXN")
                }
                if (cnxn.arg1 <= 0) throw IOException("adb: bad max payload")
                val maxPayload = minOf(AdbWire.MAX_PAYLOAD, cnxn.arg1)
                return AdbTlsShell(socket, tlsConnection, input, maxPayload, limits)
            } catch (e: AdbNotPairedException) {
                throw e
            } catch (e: IOException) {
                throw AdbWirelessPortException("adb: connection broke after STLS", e)
            }
        } catch (e: Throwable) {
            closeQuietly(connection)
            closeQuietly(socket)
            throw e
        }
    }
}

/** One adb connection carrying one `exec:` stream at a time; every received WRTE is acknowledged. */
internal class AdbTlsShell(
    private val socket: Socket,
    private val connection: AdbTlsConnection,
    private val input: DataInputStream,
    internal val maxPayload: Int,
    private val limits: AdbShellLimits = AdbShellLimits(),
) : AdbShell {
    private val output = connection.output
    private val closed = AtomicBoolean(false)
    private var nextLocalId = 1

    private class Stream(val localId: Int, val remoteId: Int, limit: Int) {
        val out = LimitedBuffer(limit)
        var received = 0L
        var closed = false
    }

    // Per command: every message resets the read timeout, so only this bounds a device that never stops.
    private var deadline = 0L

    @Synchronized
    override fun exec(command: String, limitBytes: Int): String = guarded {
        val stream = open(command, limitBytes, limits.execDeadlineMs)
        while (!stream.closed) receive(stream)
        stream.out.text()
    }

    @Synchronized
    override fun execWithInput(command: String, source: InputStream, size: Long, onSent: (Long) -> Unit): String =
        guarded {
            require(size >= 0)
            val stream = open(command, AdbShell.DEFAULT_OUTPUT_LIMIT, limits.inputDeadlineMs)
            val chunk = ByteArray(minOf(maxPayload.toLong(), maxOf(size, 1L)).toInt())
            var sent = 0L
            while (sent < size && !stream.closed) {
                val want = minOf(chunk.size.toLong(), size - sent).toInt()
                val n = readUpTo(source, chunk, want)
                if (n < want) throw IOException("adb: source ended early")
                AdbWire.write(output, AdbWire.WRTE, stream.localId, stream.remoteId, chunk, 0, n)
                // adbd's flow control: one WRTE in flight per stream, released by its OKAY.
                var acknowledged = false
                while (!acknowledged && !stream.closed) acknowledged = receive(stream)
                if (!acknowledged) break
                sent += n
                onSent(sent)
            }
            while (!stream.closed) receive(stream)
            stream.out.text()
        }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        closeQuietly(connection)
        closeQuietly(socket)
    }

    private inline fun <T> guarded(block: () -> T): T {
        if (closed.get()) throw IOException("adb: connection closed")
        try {
            return block()
        } catch (e: IOException) {
            // Mid-stream the protocol state is unknown, so the connection cannot be reused.
            close()
            throw e
        }
    }

    private fun open(command: String, limitBytes: Int, deadlineMs: Long): Stream {
        require(command.isNotEmpty() && '\u0000' !in command)
        val localId = nextLocalId++
        deadline = System.nanoTime() + deadlineMs * 1_000_000L
        AdbWire.write(output, AdbWire.OPEN, localId, 0, "exec:$command\u0000".toByteArray(Charsets.UTF_8))
        while (true) {
            val m = readMessage()
            when (m.command) {
                AdbWire.OKAY -> if (m.arg1 == localId) return Stream(localId, m.arg0, limitBytes)
                AdbWire.CLSE -> if (m.arg1 == localId) throw AdbStreamRefusedException()
                else -> stray(m)
            }
        }
    }

    /** Handles one message; returns true when it is the device's OKAY for [stream]. */
    private fun receive(stream: Stream): Boolean {
        val m = readMessage()
        // Local ids are never reused on a connection, so arg1 alone names the stream.
        val mine = m.arg1 == stream.localId
        when {
            mine && m.command == AdbWire.WRTE -> {
                stream.received += m.payload.size
                if (stream.received > limits.maxStreamBytes) throw IOException("adb: too much output")
                stream.out.write(m.payload)
                AdbWire.write(output, AdbWire.OKAY, stream.localId, stream.remoteId)
            }
            mine && m.command == AdbWire.CLSE -> {
                stream.closed = true
                AdbWire.write(output, AdbWire.CLSE, stream.localId, stream.remoteId)
            }
            mine && m.command == AdbWire.OKAY -> return true
            else -> stray(m)
        }
        return false
    }

    /** One message, waiting no longer than the read timeout or what is left of the command's deadline. */
    private fun readMessage(): AdbWire.Message {
        val left = (deadline - System.nanoTime()) / 1_000_000L
        if (left <= 0L) throw SocketTimeoutException("adb: command deadline")
        socket.soTimeout = minOf(limits.readTimeoutMs.toLong(), left).toInt()
        return AdbWire.read(input, maxPayload)
    }

    private fun stray(m: AdbWire.Message) {
        when (m.command) {
            AdbWire.OPEN -> AdbWire.write(output, AdbWire.CLSE, 0, m.arg0)
            AdbWire.OKAY, AdbWire.WRTE, AdbWire.CLSE -> Unit
            else -> throw IOException("adb: unexpected message")
        }
    }

    private fun readUpTo(source: InputStream, buffer: ByteArray, want: Int): Int {
        var n = 0
        while (n < want) {
            val r = source.read(buffer, n, want - n)
            if (r < 0) break
            n += r
        }
        return n
    }
}

/** Closes [c], which may be on its way out already; a TLS close can throw more than [IOException]. */
internal fun closeQuietly(c: Closeable?) {
    try {
        c?.close()
    } catch (_: IOException) {
    } catch (_: RuntimeException) {
    }
}

/** adbd answered OPEN with CLSE: the command never started. */
internal class AdbStreamRefusedException : IOException("adb: service refused")

/** Keeps the first [limit] bytes and silently drops the rest, so a stream can drain to its end. */
internal class LimitedBuffer(private val limit: Int) {
    private val bytes = ByteArrayOutputStream()

    fun write(data: ByteArray) {
        val room = limit - bytes.size()
        if (room > 0) bytes.write(data, 0, minOf(room, data.size))
    }

    fun text(): String = bytes.toString(Charsets.UTF_8.name())
}
