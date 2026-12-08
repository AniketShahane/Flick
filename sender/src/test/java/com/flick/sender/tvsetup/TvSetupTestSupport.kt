package com.flick.sender.tvsetup

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference

/** One RSA key for the whole test run: generating them is the slow part. */
internal val testIdentity: AdbIdentity by lazy { newAdbIdentity("flick-test") }

internal val FIXED_EKM = ByteArray(64) { (it * 3 + 1).toByte() }

/** A TLS stand-in whose "connection" is the plain socket and whose keying material is fixed. */
internal class FakeTls(private val ekm: ByteArray = FIXED_EKM) : AdbTls {
    var upgrades = 0
        private set

    override fun upgrade(socket: Socket, identity: AdbIdentity): AdbTlsConnection {
        upgrades++
        return PlainConnection(socket, ekm)
    }
}

internal class PlainConnection(private val socket: Socket, private val ekm: ByteArray) : AdbTlsConnection {
    override val input: InputStream = socket.getInputStream()
    override val output: OutputStream = socket.getOutputStream()

    override fun exportKeyingMaterial(label: String, length: Int): ByteArray {
        check(label == "adb-label\u0000" && length == 64)
        return ekm.copyOf()
    }

    override fun close() = socket.close()
}

/**
 * A one-connection server on loopback running [handler] on its own thread. The client connects
 * only after the server is listening, and [finish] joins the thread with a timeout and rethrows
 * anything the handler threw, so assertions on the device side fail the test.
 */
internal class LoopbackServer(private val handler: (Socket) -> Unit) : AutoCloseable {
    private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).apply { soTimeout = 5_000 }
    private val failure = AtomicReference<Throwable?>()
    private val thread = Thread {
        try {
            server.accept().use { socket ->
                socket.soTimeout = 5_000
                socket.tcpNoDelay = true
                handler(socket)
            }
        } catch (t: Throwable) {
            failure.set(t)
        }
    }.apply { isDaemon = true; start() }

    val endpoint = AdbEndpoint(InetAddress.getLoopbackAddress().hostAddress!!, server.localPort)

    fun connector(readTimeoutMs: Int = 5_000): (AdbEndpoint) -> Socket = { ep ->
        Socket().apply {
            soTimeout = readTimeoutMs
            tcpNoDelay = true
            connect(InetSocketAddress(ep.host, ep.port), 5_000)
        }
    }

    fun finish() {
        thread.join(10_000)
        check(!thread.isAlive) { "server thread did not finish" }
        failure.get()?.let { throw it }
    }

    override fun close() {
        try { server.close() } catch (_: IOException) {}
    }
}

/** Reads until the peer closes, so closing afterwards never resets data the peer is still sending. */
internal fun drainToEof(input: InputStream) {
    val buffer = ByteArray(4096)
    try {
        while (input.read(buffer) >= 0) Unit
    } catch (_: IOException) {
    }
}

internal fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

internal fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
