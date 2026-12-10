package com.flick.sender.logs

import com.flick.sender.library.LibraryLink
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

/** The contract's §10 vectors, and TV frames built from them. */
internal object LogsFixture {
    const val KEY = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
    const val TV_ID = "dHYtaWQtMDAwMDAwMDAwMA"
    const val KEY_ID = "a2V5LWlkLTAwMDAwMDAwMA"
    const val CLIENT_NONCE = "Y2xpZW50LW5vbmNlLTAwMA"
    const val SERVER_NONCE = "c2VydmVyLW5vbmNlLTAwMA"
    const val PEER_IP = "192.168.1.20"
    const val HOST = "192.168.1.30"
    const val PORT = 42421
    const val CLIENT_PROOF = "TzQ8l8nXxgzMalXf0LnU2mTfXZUBZa-LQwOtuOrX7SU"
    const val SERVER_PROOF = "Qlvd3MqWHv6tzmXNBuOrbaUDBwQA6ZM0ViXPfZbu1sI"

    val target = LibraryLink.Target(TV_ID, KEY_ID, KEY, PEER_IP, HOST, PORT)

    fun challenge(
        tvId: String = TV_ID,
        keyId: String = KEY_ID,
        clientNonce: String = CLIENT_NONCE,
        serverNonce: String = SERVER_NONCE,
        peerIp: String = PEER_IP,
        host: String = HOST,
        port: Int = PORT,
    ): String = """{"t":"logChallenge","v":1,"tvId":"$tvId","keyId":"$keyId","clientNonce":"$clientNonce",""" +
        """"serverNonce":"$serverNonce","peerIp":"$peerIp","serverHost":"$host","serverPort":$port}"""

    fun ready(serverNonce: String = SERVER_NONCE, proof: String = SERVER_PROOF): String =
        """{"t":"logReady","v":1,"serverNonce":"$serverNonce","proof":"$proof"}"""

    fun begin(size: Int, rawSize: Int, sha256: String, nowMs: Long = 1765246503120L, versionCode: Int = 1244): String =
        """{"t":"logBegin","v":1,"versionCode":$versionCode,"versionName":"1.0.$versionCode","nowMs":$nowMs,""" +
            """"size":$size,"rawSize":$rawSize,"sha256":"$sha256"}"""

    const val END = """{"t":"logEnd","v":1}"""
    const val FAILED = """{"t":"logFailed","v":1}"""
    const val DENIED = """{"t":"logDenied","v":1}"""

    fun gzip(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }
}
