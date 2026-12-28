package com.flick.sender.logs.upload

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Where the token and the repository name live (log-upload contract §5). */
internal interface TokenVault {
    /** False when it could not be stored; nothing is left half written. */
    fun save(token: String, repo: RepoName): Boolean

    /** The token, or null when there is none or it no longer decrypts. */
    fun token(): String?

    fun repo(): RepoName?

    fun clear()
}

/**
 * AES-256-GCM under a non-exportable Android Keystore key, `token.bin` = 12-byte IV then
 * ciphertext and tag, under `noBackupFilesDir/log-upload/`; `repo.txt` beside it in plain text.
 */
internal class KeystoreTokenVault(private val dir: File) : TokenVault {

    override fun save(token: String, repo: RepoName): Boolean = runCatching {
        dir.mkdirs()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
        val iv = cipher.iv
        check(iv.size == IV_BYTES)
        val sealed = cipher.doFinal(token.toByteArray(StandardCharsets.UTF_8))
        writeAtomically(File(dir, TOKEN_FILE), iv + sealed)
        writeAtomically(File(dir, REPO_FILE), repo.toString().toByteArray(StandardCharsets.UTF_8))
        true
    }.getOrDefault(false)

    override fun token(): String? = runCatching {
        val bytes = File(dir, TOKEN_FILE).takeIf { it.isFile }?.readBytes() ?: return null
        if (bytes.size <= IV_BYTES) return null
        val key = key(create = false) ?: return null
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES))
        String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES), StandardCharsets.UTF_8)
    }.getOrNull()

    override fun repo(): RepoName? = runCatching {
        File(dir, REPO_FILE).takeIf { it.isFile }?.readText(StandardCharsets.UTF_8)?.let(RepoName::parse)
    }.getOrNull()

    override fun clear() {
        runCatching { File(dir, TOKEN_FILE).delete() }
        runCatching { File(dir, REPO_FILE).delete() }
        runCatching { KeyStore.getInstance(KEYSTORE).apply { load(null) }.deleteEntry(ALIAS) }
    }

    private fun key(create: Boolean): SecretKey? {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        if (!create) return null
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_BITS)
                .build(),
        )
        return generator.generateKey()
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(bytes)
            out.fd.sync()
        }
        if (!tmp.renameTo(target)) {
            target.delete()
            check(tmp.renameTo(target))
        }
    }

    companion object {
        const val ALIAS = "flick_log_upload_v1"
        const val TOKEN_FILE = "token.bin"
        const val REPO_FILE = "repo.txt"
        private const val KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
        private const val KEY_BITS = 256
    }
}
