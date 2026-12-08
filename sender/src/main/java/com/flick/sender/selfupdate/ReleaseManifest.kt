package com.flick.sender.selfupdate

import com.flick.sender.library.LibraryJsonReader
import com.flick.sender.library.long
import com.flick.sender.library.str
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** `flick-phone.json` of one GitHub release (docs/design/phone-updates.md §2). */
data class ReleaseManifest(
    val versionCode: Long,
    val versionName: String,
    val commit: String,
    val size: Long,
    val sha256: String,
    /** SHA-256 of the one certificate the release is signed with. */
    val signer: String,
)

object ReleaseManifestFormat {
    const val SCHEMA = 1L
    const val APK_NAME = "flick-phone.apk"
    const val MANIFEST_NAME = "flick-phone.json"
    const val MAX_MANIFEST_BYTES = 4_096
    const val MAX_APK_BYTES = 64L * 1024 * 1024

    private val sha256Shape = Regex("[0-9a-f]{64}")
    private val commitShape = Regex("[0-9a-f]{40}")

    /** Null unless [bytes] is one strict JSON object meeting every rule of §2. Unknown members are ignored. */
    fun parse(bytes: ByteArray): ReleaseManifest? {
        if (bytes.isEmpty() || bytes.size > MAX_MANIFEST_BYTES) return null
        val text = strictUtf8(bytes) ?: return null
        val o = LibraryJsonReader.objectOnly(text) ?: return null
        if (o.long("schema") != SCHEMA) return null
        val code = o.long("versionCode")?.takeIf { it in 1L..Int.MAX_VALUE.toLong() } ?: return null
        val name = o.str("versionName")?.takeIf { it == "1.0.$code" } ?: return null
        val commit = o.str("commit")?.takeIf(commitShape::matches) ?: return null
        if (o.str("apk") != APK_NAME) return null
        val size = o.long("size")?.takeIf { it in 1L..MAX_APK_BYTES } ?: return null
        val sha256 = o.str("sha256")?.takeIf(sha256Shape::matches) ?: return null
        val signer = o.str("signer")?.takeIf(sha256Shape::matches) ?: return null
        return ReleaseManifest(code, name, commit, size, sha256, signer)
    }

    private fun strictUtf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: CharacterCodingException) {
        null
    }
}

/** Where releases live. [repo] is `owner/name`, checked by the build. */
object SelfUpdateUrls {
    /** GitHub answers with a redirect to the newest non-draft, non-prerelease release's asset. */
    fun manifest(repo: String): String =
        "https://github.com/$repo/releases/latest/download/${ReleaseManifestFormat.MANIFEST_NAME}"

    fun apk(repo: String, versionCode: Long): String =
        "https://github.com/$repo/releases/download/build-$versionCode/${ReleaseManifestFormat.APK_NAME}"
}
