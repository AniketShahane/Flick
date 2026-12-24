package com.flick.sender.media

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Turns a downloaded subtitle into bytes the TV's Media3 parsers will actually read.
 *
 * The TV picks its parser from the extension the phone sends and then trusts the content:
 * SubripParser and SsaParser honour only a UTF-8/UTF-16 BOM and otherwise read UTF-8, and
 * SubripParser skips any cue whose index line is not a bare integer or whose timing line is
 * not exactly `H:MM:SS,mmm --> H:MM:SS,mmm`. Real OpenSubtitles files miss all of that
 * often enough, so the phone re-emits them in the one shape every parser accepts and names
 * the file after what it really is.
 *
 * Pure JVM on purpose, so every rule here is unit-tested without a device.
 */
internal object SubtitleText {

    enum class Format(val extension: String) { SubRip("srt"), WebVtt("vtt"), Ssa("ass") }

    /** [charset] is the name of the encoding the source was read as, for the log line. */
    data class Decoded(val text: String, val charset: String)

    /** UTF-8 without a BOM, named for the format inside it. [cues] is null for non-SubRip. */
    class Normalized(
        val bytes: ByteArray,
        val format: Format,
        val extension: String,
        val charset: String,
        val cues: Int?,
    )

    private const val Bom = '\uFEFF'

    /** Enough of the file to tell BOM-less UTF-16 from text that merely holds a stray NUL. */
    private const val Utf16SampleBytes = 4_096

    /**
     * Hours optional and fraction optional, as in Media3; `.` accepted as well as `,`, and a
     * fraction of any length; any text after whitespace (SubRip `X1:` positions, VTT cue
     * settings) tolerated.
     */
    private val Timing = Regex(
        """^\s*(?:(\d+):)?(\d{1,2}):(\d{1,2})(?:[,.](\d+))?\s*-->\s*""" +
            """(?:(\d+):)?(\d{1,2}):(\d{1,2})(?:[,.](\d+))?(?:\s.*)?$""",
    )

    private val SsaSection = Regex("""^\s*\[(script info|events)]\s*$""", RegexOption.IGNORE_CASE)

    /**
     * Lenient UTF-8 is kept only when valid non-ASCII characters outnumber the bytes it had
     * to replace by at least this much; a legacy code page read as UTF-8 yields almost no
     * valid non-ASCII characters at all.
     */
    private const val ValidPerReplacement = 8

    /** Never throws: a subtitle in an unknown encoding still decodes, as mojibake at worst. */
    fun decode(bytes: ByteArray, languageHint: String?): Decoded {
        bomCharset(bytes)?.let { (name, skip) ->
            return Decoded(String(bytes, skip, bytes.size - skip, Charset.forName(name)), name)
        }
        utf16WithoutBom(bytes)?.let { return Decoded(String(bytes, Charset.forName(it)), it) }
        strictUtf8(bytes)?.let { return Decoded(it, "UTF-8") }
        lenientUtf8(bytes)?.let { return Decoded(it, "UTF-8 (lenient)") }
        val legacy = legacyCharset(languageHint)
        return Decoded(String(bytes, legacy), legacy.name())
    }

    fun detect(text: String): Format? {
        val lines = lines(text).map { it.trimStart(Bom) }
        val first = lines.firstOrNull { it.isNotBlank() } ?: return null
        if (first.trimStart().startsWith("WEBVTT")) return Format.WebVtt
        val hasTiming = lines.any { Timing.matches(it) }
        if (lines.any { SsaSection.matches(it) } &&
            (!hasTiming || lines.any { it.trimStart().startsWith("Dialogue:", ignoreCase = true) })
        ) {
            return Format.Ssa
        }
        return if (hasTiming) Format.SubRip else null
    }

    /**
     * SubRip re-emitted in Media3's exact shape. A cue is opened by its timing line, never by
     * its index, so missing, padded or BOM-prefixed indices survive. As in Media3, its text is
     * the non-blank lines that follow, up to the first blank line; lines outside a cue (a cue
     * whose timing line is unreadable, trailing credits) are dropped. The one tolerance for a
     * missing blank line: a timing line, or a bare integer directly followed by one, ends the
     * open cue and starts the next.
     *
     * A fraction is read as a decimal fraction of a second, first three digits kept (`1,5`,
     * `1.50` and `1,5000` are all 500 ms), because that is what every authoring tool writing
     * one means; Media3 accepts exactly three digits after a comma and skips any other cue.
     */
    fun canonicalSrt(text: String): String = cues(text).let(::emit)

    fun normalize(bytes: ByteArray, languageHint: String?, sourceExtension: String?): Normalized? {
        val decoded = decode(bytes, languageHint)
        val format = detect(decoded.text) ?: return null
        val body = lines(decoded.text).map { it.trimStart(Bom) }
        var cueCount: Int? = null
        val out = when (format) {
            Format.SubRip -> {
                val cues = cues(decoded.text)
                if (cues.isEmpty()) return null
                cueCount = cues.size
                emit(cues)
            }
            Format.WebVtt -> body.dropWhile { it.isBlank() }
                .mapIndexed { index, line -> if (index == 0) line.trimStart() else line }
                .joinToString("\n", postfix = "\n")
            Format.Ssa -> body.joinToString("\n", postfix = "\n")
        }
        val extension = if (format == Format.Ssa && sourceExtension.equals("ssa", ignoreCase = true)) {
            "ssa"
        } else {
            format.extension
        }
        return Normalized(out.toByteArray(Charsets.UTF_8), format, extension, decoded.charset, cueCount)
    }

    private class Cue(val startMs: Long, val endMs: Long, val text: MutableList<String> = ArrayList())

    private fun cues(text: String): List<Cue> {
        val out = ArrayList<Cue>()
        var open: Cue? = null
        val lines = lines(text).map { it.trimStart(Bom) }
        lines.forEachIndexed { index, line ->
            val timing = Timing.matchEntire(line)
            when {
                timing != null -> {
                    val g = timing.groupValues
                    open = Cue(millis(g[1], g[2], g[3], g[4]), millis(g[5], g[6], g[7], g[8]))
                        .also(out::add)
                }
                line.isBlank() -> open = null
                isIndex(line) && lines.getOrNull(index + 1)?.let(Timing::matches) == true -> open = null
                else -> open?.text?.add(line)
            }
        }
        return out.filter { it.text.isNotEmpty() }
    }

    private fun emit(cues: List<Cue>): String = buildString {
        cues.forEachIndexed { index, cue ->
            if (index > 0) append('\n')
            append(index + 1).append('\n')
            append(timestamp(cue.startMs)).append(" --> ").append(timestamp(cue.endMs)).append('\n')
            cue.text.forEach { append(it).append('\n') }
        }
    }

    private fun isIndex(line: String): Boolean {
        val trimmed = line.trim()
        return trimmed.isNotEmpty() && trimmed.length <= 9 && trimmed.all { it in '0'..'9' }
    }

    private fun millis(hours: String, minutes: String, seconds: String, fraction: String): Long {
        val h = hours.toLongOrNull() ?: 0L
        val ms = if (fraction.isEmpty()) 0L else fraction.take(3).padEnd(3, '0').toLong()
        return ((h * 60L + minutes.toLong()) * 60L + seconds.toLong()) * 1_000L + ms
    }

    private fun timestamp(ms: Long): String {
        val hours = ms / 3_600_000L
        val minutes = ms / 60_000L % 60L
        val seconds = ms / 1_000L % 60L
        return "${two(hours)}:${two(minutes)}:${two(seconds)},${(ms % 1_000L).toString().padStart(3, '0')}"
    }

    private fun two(value: Long): String = value.toString().padStart(2, '0')

    /** `\r\n`, lone `\r` and `\n` all end a line. */
    private fun lines(text: String): List<String> = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')

    private fun bomCharset(bytes: ByteArray): Pair<String, Int>? = when {
        bytes.startsWith(0xEF, 0xBB, 0xBF) -> "UTF-8" to 3
        bytes.startsWith(0xFF, 0xFE) -> "UTF-16LE" to 2
        bytes.startsWith(0xFE, 0xFF) -> "UTF-16BE" to 2
        else -> null
    }

    private fun ByteArray.startsWith(vararg prefix: Int): Boolean =
        size >= prefix.size && prefix.indices.all { this[it].toInt() and 0xFF == prefix[it] }

    /**
     * Checked before UTF-8 because ASCII-range UTF-16 is also valid UTF-8, NULs and all.
     * Text in the ASCII range leaves a NUL in every high byte, so one parity full of NULs
     * and the other nearly free of them is UTF-16 in that byte order.
     */
    private fun utf16WithoutBom(bytes: ByteArray): String? {
        val sample = minOf(bytes.size, Utf16SampleBytes) and 1.inv()
        val pairs = sample / 2
        if (pairs < 2) return null
        var evenNuls = 0
        var oddNuls = 0
        for (i in 0 until sample) {
            if (bytes[i].toInt() != 0) continue
            if (i % 2 == 0) evenNuls++ else oddNuls++
        }
        return when {
            oddNuls * 10 >= pairs * 3 && evenNuls * 20 <= pairs -> "UTF-16LE"
            evenNuls * 10 >= pairs * 3 && oddNuls * 20 <= pairs -> "UTF-16BE"
            else -> null
        }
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

    /**
     * UTF-8 with a few stray bytes (one line pasted from a legacy file) rather than a legacy
     * file: reading it whole in a code page would garble every accent.
     */
    private fun lenientUtf8(bytes: ByteArray): String? {
        val text = String(bytes, Charsets.UTF_8)
        val replacements = text.count { it == '\uFFFD' }
        val validNonAscii = text.count { it.code > 0x7F } - replacements
        return text.takeIf { validNonAscii > 0 && validNonAscii >= ValidPerReplacement * replacements }
    }

    /**
     * The code page a subtitle in this language was most likely saved in, by whatever
     * Windows tool its uploader used. Language codes are OpenSubtitles' own ("pt-BR",
     * "zh-TW", "ze"). Serbian goes with the Latin code page: most Serbian subtitles are in
     * Latin script.
     */
    private fun legacyCharset(languageHint: String?): Charset {
        val parts = languageHint.orEmpty().lowercase().split('-', '_')
        val language = parts.first()
        val region = parts.getOrNull(1)
        val candidates = when (language) {
            "ru", "uk", "bg", "be", "mk" -> listOf("windows-1251")
            "pl", "cs", "sk", "hu", "ro", "hr", "sl", "bs", "sq", "sr" -> listOf("windows-1250")
            "el" -> listOf("windows-1253")
            "tr" -> listOf("windows-1254")
            "he" -> listOf("windows-1255")
            "ar", "fa", "ur" -> listOf("windows-1256")
            "lt", "lv", "et" -> listOf("windows-1257")
            "vi" -> listOf("windows-1258")
            "th" -> listOf("windows-874", "x-windows-874", "TIS-620")
            "zt" -> listOf("Big5")
            "zh" -> if (region == "tw" || region == "hk") listOf("Big5") else listOf("GBK")
            "ze" -> listOf("GBK")
            "ja" -> listOf("Shift_JIS")
            "ko" -> listOf("EUC-KR")
            else -> emptyList()
        } + listOf("windows-1252", "ISO-8859-1")
        return candidates.firstNotNullOfOrNull(::supported) ?: Charsets.ISO_8859_1
    }

    private fun supported(name: String): Charset? =
        runCatching { if (Charset.isSupported(name)) Charset.forName(name) else null }.getOrNull()
}
