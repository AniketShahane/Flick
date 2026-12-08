package com.flick.sender.update

import android.content.res.AssetManager
import com.flick.sender.library.LibraryJsonReader
import com.flick.sender.library.long
import com.flick.sender.library.str
import java.io.IOException
import java.io.InputStream

/** `flick-tv.json` (contract §9): the TV build this phone build carries. */
data class CarriedTvManifest(
    val versionCode: Int,
    val versionName: String,
    val size: Long,
    val sha256: String,
) {
    companion object {
        /** Null unless every field is present and inside the limits the TV applies to an offer. */
        fun parse(text: String): CarriedTvManifest? {
            val o = LibraryJsonReader.objectOnly(text) ?: return null
            val code = o.long("versionCode")?.takeIf(UpdateProtocol::versionCodeValue)?.toInt() ?: return null
            val name = o.str("versionName")?.takeIf(UpdateProtocol::versionNameValue) ?: return null
            val size = o.long("size")?.takeIf { it in 1L..UpdateProtocol.MAX_APK_BYTES } ?: return null
            val sha256 = o.str("sha256")?.takeIf(UpdateProtocol::sha256Value) ?: return null
            return CarriedTvManifest(code, name, size, sha256)
        }
    }
}

/** The carried TV build. Absent from benchmark, profile and Play builds, which then offer no update. */
internal interface CarriedTvBuild {
    val manifest: CarriedTvManifest

    /** A fresh stream over exactly the APK bytes the manifest describes. Blocking. */
    @Throws(IOException::class)
    fun open(): InputStream
}

internal class AssetCarriedTvBuild private constructor(
    private val assets: AssetManager,
    override val manifest: CarriedTvManifest,
) : CarriedTvBuild {

    override fun open(): InputStream = assets.open(APK)

    companion object {
        const val APK = "flick-tv.apk"
        const val MANIFEST = "flick-tv.json"
        private const val MANIFEST_MAX_BYTES = 4_096

        /** Blocking. Null when either asset is missing or the manifest does not describe the APK. */
        fun load(assets: AssetManager): CarriedTvBuild? {
            val text = try {
                assets.open(MANIFEST).use { input ->
                    val bytes = input.readNBytesCompat(MANIFEST_MAX_BYTES + 1)
                    if (bytes.size > MANIFEST_MAX_BYTES) return null
                    String(bytes, Charsets.UTF_8)
                }
            } catch (_: IOException) {
                return null
            }
            val manifest = CarriedTvManifest.parse(text) ?: return null
            val length = try {
                // Stored uncompressed, so the platform can report its length without a read.
                assets.openFd(APK).use { it.length }
            } catch (_: IOException) {
                return null
            }
            if (length != manifest.size) return null
            return AssetCarriedTvBuild(assets, manifest)
        }

        private fun InputStream.readNBytesCompat(limit: Int): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(1_024)
            while (out.size() < limit) {
                val read = read(buffer, 0, minOf(buffer.size, limit - out.size()))
                if (read < 0) break
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }
    }
}
