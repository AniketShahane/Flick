package com.flick.sender.tvsetupprobe

import com.flick.sender.tvsetup.AdbIdentity
import com.flick.sender.tvsetup.AdbTls
import com.flick.sender.tvsetup.AdbTlsConnection
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.tls.Certificate
import org.bouncycastle.tls.CertificateEntry
import org.bouncycastle.tls.CertificateRequest
import org.bouncycastle.tls.DefaultTlsClient
import org.bouncycastle.tls.ProtocolVersion
import org.bouncycastle.tls.SignatureAndHashAlgorithm
import org.bouncycastle.tls.TlsAuthentication
import org.bouncycastle.tls.TlsClientProtocol
import org.bouncycastle.tls.TlsCredentials
import org.bouncycastle.tls.TlsServerCertificate
import org.bouncycastle.tls.crypto.TlsCryptoParameters
import org.bouncycastle.tls.crypto.impl.jcajce.JcaDefaultTlsCredentialedSigner
import org.bouncycastle.tls.crypto.impl.jcajce.JcaTlsCrypto
import org.bouncycastle.tls.crypto.impl.jcajce.JcaTlsCryptoProvider
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.security.SecureRandom

/**
 * [AdbTls] for a desktop JVM, which has no public keying-material export: TLS 1.3 with the
 * identity's client certificate, any server certificate accepted, as the phone's adapter does.
 */
class BcAdbTls : AdbTls {
    override fun upgrade(socket: Socket, identity: AdbIdentity): AdbTlsConnection {
        val crypto = JcaTlsCryptoProvider().setProvider(BouncyCastleProvider()).create(SecureRandom()) as JcaTlsCrypto
        val protocol = TlsClientProtocol(socket.getInputStream(), socket.getOutputStream())
        val client = Client(crypto, identity)
        protocol.connect(client)
        return object : AdbTlsConnection {
            override val input: InputStream = protocol.inputStream
            override val output: OutputStream = protocol.outputStream
            override fun exportKeyingMaterial(label: String, length: Int): ByteArray = client.export(label, length)
            override fun close() = protocol.close()
        }
    }

    private class Client(private val crypto: JcaTlsCrypto, private val identity: AdbIdentity) : DefaultTlsClient(crypto) {
        override fun getSupportedVersions(): Array<ProtocolVersion> = ProtocolVersion.TLSv13.only()

        private var exported: ByteArray? = null

        // This TLS stack releases keying material only while it reports the handshake complete.
        override fun notifyHandshakeComplete() {
            super.notifyHandshakeComplete()
            exported = context.exportKeyingMaterial(EXPORT_LABEL, null, EXPORT_LENGTH)
        }

        fun export(label: String, length: Int): ByteArray {
            require(label == EXPORT_LABEL && length == EXPORT_LENGTH) { "only adb pairing's export is captured" }
            return exported?.copyOf() ?: throw IOException("tls: no keying material")
        }

        override fun getAuthentication(): TlsAuthentication = object : TlsAuthentication {
            override fun notifyServerCertificate(serverCertificate: TlsServerCertificate) = Unit

            override fun getClientCredentials(request: CertificateRequest): TlsCredentials {
                val entry = CertificateEntry(crypto.createCertificate(identity.certificate.encoded), null)
                val certificate = Certificate(request.certificateRequestContext, arrayOf(entry))
                return JcaDefaultTlsCredentialedSigner(
                    TlsCryptoParameters(context),
                    crypto,
                    identity.keyPair.private,
                    certificate,
                    SignatureAndHashAlgorithm.rsa_pss_rsae_sha256,
                )
            }
        }
    }

    private companion object {
        const val EXPORT_LABEL = "adb-label\u0000"
        const val EXPORT_LENGTH = 64
    }
}
