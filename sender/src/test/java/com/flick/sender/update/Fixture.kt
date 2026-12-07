package com.flick.sender.update

import com.flick.sender.library.LibraryLink

/** The contract's §11 vectors, and TV frames built from them. */
internal object Fixture {
    const val KEY = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
    const val TV_ID = "dHYtaWQtMDAwMDAwMDAwMA"
    const val KEY_ID = "a2V5LWlkLTAwMDAwMDAwMA"
    const val CLIENT_NONCE = "Y2xpZW50LW5vbmNlLTAwMA"
    const val SERVER_NONCE = "c2VydmVyLW5vbmNlLTAwMA"
    const val PEER_IP = "192.168.1.20"
    const val HOST = "192.168.1.30"
    const val PORT = 42421
    const val CLIENT_PROOF = "dZgT8hGb1xsalk3ZgL-3pkmMlVz3jvsRyzvVKK0bhI8"
    const val SERVER_PROOF = "JT4draTByt5sTmISiBeXkzcd4-77cpyRzaPOHW6qqPo"

    val target = LibraryLink.Target(TV_ID, KEY_ID, KEY, PEER_IP, HOST, PORT)

    fun challenge(
        tvId: String = TV_ID,
        keyId: String = KEY_ID,
        clientNonce: String = CLIENT_NONCE,
        serverNonce: String = SERVER_NONCE,
        peerIp: String = PEER_IP,
        host: String = HOST,
        port: Int = PORT,
    ): String = """{"t":"updChallenge","v":1,"tvId":"$tvId","keyId":"$keyId","clientNonce":"$clientNonce",""" +
        """"serverNonce":"$serverNonce","peerIp":"$peerIp","serverHost":"$host","serverPort":$port}"""

    fun ready(serverNonce: String = SERVER_NONCE, proof: String = SERVER_PROOF): String =
        """{"t":"updReady","v":1,"serverNonce":"$serverNonce","proof":"$proof"}"""

    fun status(versionCode: Int, allowed: Boolean = true, busy: Boolean = false): String =
        """{"t":"updStatus","v":1,"versionCode":$versionCode,"versionName":"1.0.$versionCode","installAllowed":$allowed,"busy":$busy}"""
}
