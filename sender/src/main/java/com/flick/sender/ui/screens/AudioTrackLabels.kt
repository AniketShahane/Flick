package com.flick.sender.ui.screens

import com.flick.sender.net.AudioTrack
import java.util.Locale

/** The codecs a viewer knows by a name; anything else goes unnamed rather than as a mime. */
internal enum class AudioFormat { DOLBY_ATMOS, DOLBY_DIGITAL_PLUS, DOLBY_DIGITAL, DOLBY_TRUEHD, DTS, DTS_HD, DTS_X, AAC, OPUS, FLAC, MP3, PCM }

/**
 * The words a row is built from, resolved by the caller: the composable passes string
 * resources, the JVM tests pass plain English. Keeps every user-facing word in
 * `strings.xml` while the arrangement of them stays testable without a device.
 */
internal data class AudioTrackWords(
    val track: (Int) -> String,
    val mono: String,
    val stereo: String,
    val surround51: String,
    val surround71: String,
    val channels: (Int) -> String,
    val format: (AudioFormat) -> String,
)

/** One row's text. [detail] is joined for display and spoken as separate phrases. */
internal data class AudioTrackLabel(val title: String, val detail: List<String>)

internal object AudioTrackLabels {
    /**
     * By the mime Media3 reports. The `;profile=` suffixes are how it tells DTS:X and
     * DTS Express apart from the families they extend, so they are matched before them.
     */
    fun format(mime: String): AudioFormat? = when (mime.lowercase(Locale.ROOT).removePrefix("audio/")) {
        "eac3-joc" -> AudioFormat.DOLBY_ATMOS
        "eac3" -> AudioFormat.DOLBY_DIGITAL_PLUS
        "ac3" -> AudioFormat.DOLBY_DIGITAL
        "true-hd" -> AudioFormat.DOLBY_TRUEHD
        "vnd.dts" -> AudioFormat.DTS
        "vnd.dts.hd", "vnd.dts.hd;profile=lbr" -> AudioFormat.DTS_HD
        "vnd.dts.uhd", "vnd.dts.uhd;profile=p2" -> AudioFormat.DTS_X
        "mp4a-latm" -> AudioFormat.AAC
        "opus" -> AudioFormat.OPUS
        "flac" -> AudioFormat.FLAC
        "mpeg" -> AudioFormat.MP3
        "raw" -> AudioFormat.PCM
        else -> null
    }

    /** 0 is the TV saying it could not count them, which is not worth a word. */
    fun channels(count: Int, words: AudioTrackWords): String? = when (count) {
        0 -> null
        1 -> words.mono
        2 -> words.stereo
        6 -> words.surround51
        8 -> words.surround71
        else -> words.channels(count)
    }

    /** The phone's own name for [lang], or null for `und` and tags no locale can name. */
    fun languageName(lang: String, locale: Locale = Locale.getDefault()): String? {
        if (lang.equals(AudioTrack.UNDETERMINED, ignoreCase = true)) return null
        val name = runCatching { Locale.forLanguageTag(lang).getDisplayLanguage(locale) }.getOrNull()
        return name?.takeIf { it.isNotBlank() && !it.equals(lang, ignoreCase = true) }
            ?.replaceFirstChar { if (it.isLowerCase()) it.titlecase(locale) else it.toString() }
    }

    fun label(track: AudioTrack, words: AudioTrackWords, locale: Locale = Locale.getDefault()): AudioTrackLabel {
        val language = languageName(track.lang, locale)
        val title = language ?: track.name.takeIf { it.isNotEmpty() } ?: words.track(track.index + 1)
        val detail = buildList {
            // The container's title earns its place only where it says more than the
            // language: "Director's commentary" does, "English" under "English" does not.
            if (track.name.isNotEmpty() && track.name != title && !track.name.equals(language, ignoreCase = true)) {
                add(track.name)
            }
            channels(track.channels, words)?.let(::add)
            format(track.mime)?.let { add(words.format(it)) }
        }
        return AudioTrackLabel(title, detail)
    }

    /**
     * Every row's text. Two rows that would read identically — same language, same layout,
     * same codec, no titles — are told apart by their track numbers, because a viewer
     * choosing between two "English · 5.1" rows has nothing else to go on.
     */
    fun labels(tracks: List<AudioTrack>, words: AudioTrackWords, locale: Locale = Locale.getDefault()): List<AudioTrackLabel> {
        val plain = tracks.map { label(it, words, locale) }
        val counts = plain.groupingBy { it }.eachCount()
        return plain.mapIndexed { position, label ->
            if ((counts[label] ?: 0) > 1) label.copy(detail = label.detail + words.track(tracks[position].index + 1))
            else label
        }
    }
}
