package com.flick.sender.tvsetup

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.security.KeyPair
import java.security.cert.X509Certificate

/** A TV's adb service on the LAN: its pairing port or its connect port. */
data class AdbEndpoint(val host: String, val port: Int)

/**
 * This phone's adb identity for one setup: a fresh RSA-2048 key (exponent 65537) and a
 * self-signed certificate over it. Held in memory for one setup and never stored, so once
 * setup ends the TV holds a paired key that nobody has.
 */
class AdbIdentity(val keyPair: KeyPair, val certificate: X509Certificate, val name: String)

/** One TLS client connection whose handshake has completed. */
interface AdbTlsConnection : Closeable {
    val input: InputStream
    val output: OutputStream

    /** RFC 5705 keying material. adb pairing asks for label `adb-label\u0000`, no context, 64 bytes. */
    @Throws(IOException::class)
    fun exportKeyingMaterial(label: String, length: Int): ByteArray
}

/** The platform's TLS stack, behind an interface so the adb protocol runs on the JVM in tests. */
fun interface AdbTls {
    /**
     * Wraps the already connected [socket] in TLS 1.3, presenting [identity]'s certificate and
     * accepting any server certificate. Blocking; the handshake has completed on return.
     */
    @Throws(IOException::class)
    fun upgrade(socket: Socket, identity: AdbIdentity): AdbTlsConnection
}

/** How a pairing attempt ended. */
sealed interface PairOutcome {
    data object Paired : PairOutcome

    /** The SPAKE2 exchange did not agree: the code typed is not the one the TV shows. */
    data object WrongCode : PairOutcome

    /** Anything else; [reason] is a fixed token for logs, never shown or built from peer text. */
    data class Failed(val reason: String) : PairOutcome {
        /** What was thrown, for logs only; no part of equality. */
        var cause: Throwable? = null
            private set

        constructor(reason: String, cause: Throwable?) : this(reason) {
            this.cause = cause
        }
    }
}

/** An adb connection to a TV, authenticated with a paired [AdbIdentity]. One command at a time. */
interface AdbShell : Closeable {
    /** Runs `exec:<command>` and returns its output, cut at [limitBytes]. Blocking. */
    @Throws(IOException::class)
    fun exec(command: String, limitBytes: Int = DEFAULT_OUTPUT_LIMIT): String

    /**
     * Runs `exec:<command>`, writes exactly [size] bytes from [source] into it, reporting the
     * running total to [onSent], then returns the command's output. Blocking.
     */
    @Throws(IOException::class)
    fun execWithInput(command: String, source: InputStream, size: Long, onSent: (Long) -> Unit): String

    companion object {
        const val DEFAULT_OUTPUT_LIMIT = 64 * 1024
    }
}

/** adbd refused this identity at connect: it was never paired, or the pairing was forgotten. */
class AdbNotPairedException(message: String) : IOException(message)

/** The port took the connection and closed it before answering adb's greeting. */
class AdbHungUpException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** adbd's Wireless debugging port answered as itself, and the connection then broke before it was up. */
class AdbWirelessPortException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** What setup needs from the network, so the flow can be driven by fakes in tests. */
interface TvSetupBackend {
    /** A fresh identity for one setup. */
    fun newIdentity(): AdbIdentity

    /**
     * Pairs [identity] with the TV's pairing port using the 6-digit [code]. Blocking.
     * [onSocket] gets the raw socket before anything blocks on it, so a cancel can close it;
     * it may throw [IOException] to abandon the attempt.
     */
    fun pair(endpoint: AdbEndpoint, code: String, identity: AdbIdentity, onSocket: (Socket) -> Unit): PairOutcome

    /** Connects to the TV's connect port as [identity]. Blocking. [onSocket] as for [pair]. */
    @Throws(IOException::class)
    fun connect(endpoint: AdbEndpoint, identity: AdbIdentity, onSocket: (Socket) -> Unit): AdbShell

    /**
     * The TCP ports [host] has open, each given to [onOpen] as it is found. Blocking until the
     * search ends or [cancelled] says to stop.
     */
    fun openPorts(host: String, cancelled: () -> Boolean, onOpen: (Int) -> Unit): PortScanResult
}

/** One adb service a TV advertises over mDNS. */
data class DiscoveredAdbService(val kind: Kind, val instanceName: String, val endpoint: AdbEndpoint) {
    enum class Kind { PAIRING, CONNECT }
}
