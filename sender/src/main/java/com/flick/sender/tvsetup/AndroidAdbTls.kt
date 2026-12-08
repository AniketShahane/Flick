package com.flick.sender.tvsetup

import android.annotation.SuppressLint
import android.net.ssl.SSLSockets
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

/** [AdbTls] on the platform's TLS stack; RFC 5705 export is public API only from Android 10. */
@RequiresApi(Build.VERSION_CODES.Q)
class AndroidAdbTls : AdbTls {

    override fun upgrade(socket: Socket, identity: AdbIdentity): AdbTlsConnection {
        val context = SSLContext.getInstance(PROTOCOL)
        context.init(arrayOf(IdentityKeyManager(identity)), arrayOf(AnyServerTrustManager()), null)
        val host = socket.inetAddress?.hostAddress ?: throw IOException("tls: socket not connected")
        val tls = context.socketFactory.createSocket(socket, host, socket.port, true) as SSLSocket
        try {
            tls.enabledProtocols = arrayOf(PROTOCOL)
            tls.useClientMode = true
            tls.startHandshake()
            if (!SSLSockets.isSupportedSocket(tls)) throw IOException("tls: keying material export unsupported")
            return PlatformConnection(tls)
        } catch (e: Throwable) {
            closeQuietly(tls)
            throw e
        }
    }

    private class PlatformConnection(private val socket: SSLSocket) : AdbTlsConnection {
        override val input: InputStream = socket.inputStream
        override val output: OutputStream = socket.outputStream

        override fun exportKeyingMaterial(label: String, length: Int): ByteArray =
            SSLSockets.exportKeyingMaterial(socket, label, null, length)
                ?: throw IOException("tls: no keying material")

        // Conscrypt sends close_notify under a network StrictMode guard that throws a RuntimeException on the main thread.
        override fun close() = closeQuietly(socket)
    }

    /** Offers the setup's one certificate whatever the server asks for; adbd checks the key itself. */
    private class IdentityKeyManager(private val identity: AdbIdentity) : X509ExtendedKeyManager() {
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = ALIAS
        override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = ALIAS
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
        override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
            if (alias == ALIAS) arrayOf(identity.certificate) else null
        override fun getPrivateKey(alias: String?): PrivateKey? = if (alias == ALIAS) identity.keyPair.private else null
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
    }

    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager") // adb clients never authenticate adbd; the pairing code authenticates it via SPAKE2 bound to this session.
    private class AnyServerTrustManager : X509ExtendedTrustManager() {
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = Unit
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = throw UnsupportedClient()
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = throw UnsupportedClient()
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = throw UnsupportedClient()
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private class UnsupportedClient : java.security.cert.CertificateException("tls: client side only")

    private companion object {
        const val PROTOCOL = "TLSv1.3"
        const val ALIAS = "adb"
    }
}

/** Setup's network side on the real platform. */
@RequiresApi(Build.VERSION_CODES.Q)
class PlatformTvSetupBackend : TvSetupBackend {
    private val tls = AndroidAdbTls()

    override fun newIdentity(): AdbIdentity = newAdbIdentity(IDENTITY_NAME)

    override fun pair(endpoint: AdbEndpoint, code: String, identity: AdbIdentity, onSocket: (Socket) -> Unit): PairOutcome =
        AdbPairing.pair(endpoint, code, identity, tls) {
            openAdbSocket(it, AdbPairing.CONNECT_TIMEOUT_MS, AdbPairing.READ_TIMEOUT_MS, onSocket)
        }

    override fun connect(endpoint: AdbEndpoint, identity: AdbIdentity, onSocket: (Socket) -> Unit): AdbShell =
        AdbConnector.connect(endpoint, identity, tls) {
            openAdbSocket(it, AdbConnector.CONNECT_TIMEOUT_MS, AdbConnector.HANDSHAKE_TIMEOUT_MS, onSocket)
        }

    override fun openPorts(host: String, cancelled: () -> Boolean, onOpen: (Int) -> Unit): PortScanResult =
        AdbPortScan.scan(host, cancelled = cancelled, onOpen = onOpen)

    private companion object {
        /** What the TV lists under paired devices; fixed so it never names this phone or its owner. */
        const val IDENTITY_NAME = "flick-phone"
    }
}
