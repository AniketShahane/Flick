package com.flick.sender.media

import java.text.Normalizer
import java.util.Locale

enum class VideoEdition {
    DIRECTORS_CUT,
    EXTENDED_CUT,
    FINAL_CUT,
    SPECIAL_EDITION,
    ULTIMATE_EDITION,
    COLLECTORS_EDITION,
    THEATRICAL_CUT,
    IMAX_EDITION,
    UNRATED,
    REDUX,
}

/** A filename-derived title and the structured fields safe to send to a search API. */
data class ParsedVideoName(
    val originalName: String,
    val displayName: String,
    val title: String?,
    val year: Int?,
    val season: Int?,
    val episode: Int?,
    val edition: VideoEdition?,
    val searchEligible: Boolean,
) {
    val searchQuery: String get() = title.takeIf { searchEligible }.orEmpty()
}

/**
 * Filename presentation and search parsing share this one decision. Files are never renamed.
 *
 * A release name is a title followed by metadata: a year or an episode, then technical tags
 * (resolution, bit depth, codecs, source, audio, size, release group, site). The title ends at
 * the first token that can only be metadata, so everything after it goes together, release
 * groups no list could name included. Words that are also ordinary title words (`Web`,
 * `English`, `4K`, `Extended`) end the title only where the tokens after them prove they are
 * tags. A name with no metadata only loses its extension and its scene separators.
 */
object VideoNames {
    private val VideoExtensions = setOf(
        "3g2", "3gp", "asf", "avi", "divx", "f4v", "flv", "m2ts", "m2v", "m4v",
        "mkv", "mov", "mp4", "mpeg", "mpeg2", "mpg", "mpv", "mts", "ogv", "rm",
        "rmvb", "ts", "vob", "webm", "wmv",
    )

    /**
     * Every caller shares one memo: the library walk on each resume, the art prefetch, the TV
     * catalog, search and every tile in composition all parse the same few hundred names.
     * Safe only because [parseUncached] is a pure function of the raw name and its result is
     * immutable. Synchronized because those callers run on the main thread, IO and Default.
     */
    private val ParseMemo = object : LinkedHashMap<String, ParsedVideoName>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ParsedVideoName>?): Boolean =
            size > PARSE_MEMO_CAPACITY
    }

    /** Bounded so a phone with an unusually large library cannot grow the memo without limit. */
    internal const val PARSE_MEMO_CAPACITY = 2_048

    fun parse(rawName: String): ParsedVideoName {
        synchronized(ParseMemo) { ParseMemo[rawName]?.let { return it } }
        val parsed = parseUncached(rawName)
        synchronized(ParseMemo) { ParseMemo[rawName] = parsed }
        return parsed
    }

    internal fun memoSizeForTest(): Int = synchronized(ParseMemo) { ParseMemo.size }

    internal fun clearMemoForTest() = synchronized(ParseMemo) { ParseMemo.clear() }

    internal fun parseUncached(rawName: String): ParsedVideoName {
        val original = safeFileName(rawName)
        val base = removeFinalVideoExtension(original)
        if (base.isBlank() || isOpaque(base)) {
            return ParsedVideoName(original, base, null, null, null, null, null, false)
        }
        return structured(original, base) ?: unstructured(original, base)
    }

    fun displayName(rawName: String, simplify: Boolean, editionLabel: String?): String =
        if (simplify) format(parse(rawName), editionLabel) else safeFileName(rawName)

    fun format(parsed: ParsedVideoName, editionLabel: String?): String =
        editionLabel?.let { "${parsed.displayName} - $it" } ?: parsed.displayName

    fun safeFileName(rawName: String): String {
        val leaf = rawName.substringAfterLast('/').substringAfterLast('\\')
        val safe = StringBuilder(leaf.length)
        leaf.codePoints().forEach { codePoint ->
            when {
                codePoint in UnsafeFormatCodePoints -> Unit
                Character.getType(codePoint) == Character.CONTROL.toInt() -> safe.append(' ')
                Character.getType(codePoint) == Character.SURROGATE.toInt() -> Unit
                else -> safe.appendCodePoint(codePoint)
            }
        }
        return Normalizer.normalize(safe.toString(), Normalizer.Form.NFC).cleanSpacing()
    }

    // Structured names ----------------------------------------------------------------------

    private fun structured(original: String, base: String): ParsedVideoName? {
        val respelled = respell(base)
        val text = prepare(respelled)
        val tokens = tokenize(text)
        if (tokens.isEmpty()) return null
        val start = titleStart(text, tokens) ?: return null
        val count = tokens.size
        val first = start.index

        // A name in one case throughout gives no signal in a word's case. Judged before
        // respelling, which writes `10 BIT` as `10bit`.
        val cased = prepare(base).let { it.any(Char::isLowerCase) && it.any(Char::isUpperCase) }
        val episode = (first until count).firstNotNullOfOrNull { episodeAt(tokens, it, first, start.strippedGroup) }
        val anchor = (first + 1 until count).firstOrNull { endsTitle(tokens, it, first, cased) }
        val date = (first + 1 until count).firstOrNull { dateAt(tokens, it) }
        val useEpisode = episode != null && (anchor == null || episode.start <= anchor ||
            (anchor until episode.start).all { tokens[it].isMetadata })
        val chosenEpisode = episode?.takeIf { useEpisode }
        val nonYearEnd = listOfNotNull(anchor, date, chosenEpisode?.start).minOrNull()
        val dated = date != null && date == nonYearEnd

        var titleEnd = nonYearEnd ?: count
        var yearIndex: Int? = null
        if (chosenEpisode != null) {
            titleEnd = skipBackDashes(tokens, titleEnd, first)
            if (titleEnd - 1 > first && tokens[titleEnd - 1].isYear) {
                yearIndex = titleEnd - 1
                titleEnd = yearIndex
            }
        } else if (!dated) {
            yearIndex = (first + 1 until titleEnd).lastOrNull { releaseYearAt(text, tokens, it) }
            if (yearIndex != null) titleEnd = yearIndex
            if (yearIndex == null && nonYearEnd != null) {
                yearIndex = (nonYearEnd until count).firstOrNull { yearAfterTitleAt(tokens, it, nonYearEnd) }
            }
        }
        titleEnd = skipBackDashes(tokens, titleEnd, first)
        val trimmedLead = first > 0 || start.strippedGroup || text.length != respelled.length
        if (nonYearEnd == null && yearIndex == null && !trimmedLead) return null

        val titleText = titleText(text, tokens, start, titleEnd, cut = titleEnd < count)
        val year = if (dated) null else yearIndex?.let { tokens[it].text.toInt() } ?: start.year
        val episodeTag = chosenEpisode?.tag()
        val dateTag = if (dated) dateTag(tokens, date!!) else null
        if (titleText.isEmpty() && episodeTag == null && dateTag == null) return null
        if (isOpaque(titleText)) return null
        // `1917 (2019)`, `24 S01E01`, `1917 1080p`: a number is a title only beside metadata.
        if (titleText.isNotEmpty() && titleText.none(Char::isLetter) && year == null && episodeTag == null &&
            anchor == null
        ) return null

        val edition = editionOf(
            (titleEnd until count)
                .filterNot { it == yearIndex || (chosenEpisode != null && it in chosenEpisode.start until chosenEpisode.end) }
                .map { tokens[it].core },
        )
        val display = buildList {
            if (titleText.isNotEmpty()) add(titleText)
            year?.let { add("($it)") }
            episodeTag?.let(::add)
            dateTag?.let(::add)
        }.joinToString(" ")
        val title = titleText.takeIf { it.isNotEmpty() }
        return ParsedVideoName(
            originalName = original,
            displayName = display,
            title = title,
            year = year,
            season = chosenEpisode?.season,
            episode = chosenEpisode?.episode,
            edition = edition,
            searchEligible = title != null && title.any(Char::isLetterOrDigit),
        )
    }

    private fun unstructured(original: String, base: String): ParsedVideoName {
        val query = base.replace(SceneSeparatorRun, " ").cleanSpacing()
        val words = tokenize(prepare(respell(base)))
        val opaque = isOpaque(query) || words.all { it.kind.isTag || it.core.all(Char::isDigit) }
        val eligible = !opaque && query.any(Char::isLetter)
        return ParsedVideoName(
            originalName = original,
            displayName = if (opaque) base else readableSeparators(base).cleanSpacing().ifEmpty { base },
            title = query.takeIf { eligible },
            year = null,
            season = null,
            episode = null,
            edition = null,
            searchEligible = eligible,
        )
    }

    // Tokens --------------------------------------------------------------------------------

    private enum class Kind(val isTag: Boolean) {
        WORD(false),
        /** Can only be metadata: ends the title wherever it appears after the first word. */
        STRONG(true),
        /** A tag that is also a short title word (`4K`, `HDR`, `HD`): a tag before more tags or at the end. */
        WEAK_TECH(true),
        /** A language or audio word (`English`, `Dual`, `Dubbed`): a tag only before more tags. */
        WEAK_WORD(true),
        /** A release word (`Web`, `Proper`, `Complete`): a tag only before a technical tag. */
        SUFFIX(true),
        /** `Extended`, `Unrated`, `IMAX`: a tag before a year or more tags. */
        EDITION(true),
    }

    private class Token(
        val text: String,
        val start: Int,
        val end: Int,
        /** The bracket group this token sits in, or -1. */
        val group: Int,
        /** The opening bracket of that group, or -1. */
        val groupStart: Int,
        val firstInGroup: Boolean,
        val onlyInGroup: Boolean,
    ) {
        val lower: String = text.lowercase(Locale.ROOT)
        val core: String = lower.trim('-', '–', '—').ifEmpty { lower }
        val isDash: Boolean = text.all { it == '-' || it == '–' || it == '—' }
        val isYear: Boolean = isYearText(text)
        val kind: Kind = if (isDash) Kind.WORD else kindOf(core, group >= 0 && onlyInGroup)
        val isMetadata: Boolean get() = kind.isTag || isDash || isYear
        val charStart: Int get() = if (firstInGroup && groupStart >= 0) groupStart else start
    }

    private class TitleStart(val index: Int, val strippedGroup: Boolean, val year: Int?)

    private class Episode(
        val start: Int,
        val end: Int,
        val season: Int?,
        val episode: Int?,
        val lastSeason: Int? = null,
        val lastEpisode: Int? = null,
    ) {
        fun tag(): String? {
            val seasons = season?.let { first ->
                "S%02d".format(Locale.ROOT, first) +
                    (lastSeason?.takeIf { it > first }?.let { "-S%02d".format(Locale.ROOT, it) } ?: "")
            }
            val episodes = episode?.let { first ->
                "E%02d".format(Locale.ROOT, first) +
                    (lastEpisode?.takeIf { it > first }?.let { "-E%02d".format(Locale.ROOT, it) } ?: "")
            }
            return listOfNotNull(seasons, episodes).joinToString("").ifEmpty { null }
        }
    }

    /** Spellings that separators would split into pieces that no longer look technical. */
    private fun respell(base: String): String =
        Respellings.fold(base) { text, (pattern, replacement) -> pattern.replace(text, replacement) }

    /** Drops leading site banners; a kebab-case name's hyphens become its separators. */
    private fun prepare(respelled: String): String {
        var text = respelled
        var previous: String
        do {
            previous = text
            for (pattern in SitePrefixes) text = pattern.replaceFirst(text, "")
        } while (text != previous && text.isNotBlank())
        if (text.isBlank()) text = respelled
        return kebabAsSeparators(text)
    }

    /** `the-matrix-1999-1080p-bluray`: hyphens are this name's only separators. */
    private fun kebabAsSeparators(text: String): String {
        if (text.any { it.isWhitespace() || it == '.' || it == '_' } || '-' !in text) return text
        val parts = text.split('-').filter(String::isNotEmpty)
        if (parts.size < 2) return text
        val structured = parts.drop(1).any { part ->
            val lower = part.lowercase(Locale.ROOT)
            isTechnicalPart(lower) || isYearText(lower)
        }
        return if (structured) text.replace('-', ' ') else text
    }

    private fun isTechnicalPart(lower: String): Boolean {
        val kind = kindOf(lower, false)
        return kind == Kind.STRONG || kind == Kind.WEAK_TECH || SeasonEpisode.matches(lower)
    }

    private fun tokenize(text: String): List<Token> {
        val openStack = ArrayList<Pair<Int, Int>>() // (group id, opening char index)
        val groupTokenCount = HashMap<Int, Int>()
        var nextGroup = 0
        var index = 0
        val raw = ArrayList<IntArray>() // start, end, group, groupStart
        while (index < text.length) {
            val char = text[index]
            when {
                char in OpenBrackets -> {
                    openStack.add(nextGroup++ to index)
                    index++
                }
                char in CloseBrackets -> {
                    if (openStack.isNotEmpty()) openStack.removeAt(openStack.lastIndex)
                    index++
                }
                isSeparator(char) -> index++
                else -> {
                    val start = index
                    while (index < text.length && !isSeparator(text[index]) &&
                        text[index] !in OpenBrackets && text[index] !in CloseBrackets
                    ) index++
                    val group = openStack.lastOrNull()
                    raw.add(intArrayOf(start, index, group?.first ?: -1, group?.second ?: -1))
                    group?.let { groupTokenCount[it.first] = (groupTokenCount[it.first] ?: 0) + 1 }
                }
            }
        }
        val tokens = ArrayList<Token>(raw.size)
        val seenGroups = HashSet<Int>()
        for ((start, end, group, groupStart) in raw) {
            val first = group >= 0 && seenGroups.add(group)
            val only = group >= 0 && groupTokenCount[group] == 1
            splitAtTag(text.substring(start, end)).forEach { (offset, piece) ->
                tokens.add(Token(piece, start + offset, start + offset + piece.length, group, groupStart, first && offset == 0, only))
            }
        }
        return tokens
    }

    /**
     * `Spider-Man-1080p` is the title `Spider-Man` and a tag; `S1-E1-WEB-DL-1080p` is a run
     * of tags; `Spider-Man` and `x264-GROUP` stay whole.
     */
    private fun splitAtTag(word: String): List<Pair<Int, String>> {
        if ('-' !in word) return listOf(0 to word)
        val parts = word.split('-')
        val lowerParts = parts.map { it.lowercase(Locale.ROOT) }
        val strongAt = lowerParts.indices.drop(1).filter { k -> lowerParts[k].isNotEmpty() && isTechnicalPart(lowerParts[k]) }
        if (strongAt.isEmpty()) return listOf(0 to word)
        val head = lowerParts.first()
        val headIsMetadata = kindOf(head, false).isTag || isYearText(head) || SeasonOnly.matches(head) ||
            SeasonEpisode.matches(head)
        if (headIsMetadata) {
            var offset = 0
            return buildList {
                parts.forEach { part ->
                    if (part.isNotEmpty()) add(offset to part)
                    offset += part.length + 1
                }
            }
        }
        val k = strongAt.first()
        if (lowerParts.subList(0, k).any { it.isNotEmpty() && kindOf(it, false).isTag }) return listOf(0 to word)
        val offset = parts.subList(0, k).sumOf { it.length + 1 }
        return listOf(0 to word.substring(0, offset - 1), offset to word.substring(offset))
    }

    /**
     * Where the title begins: after leading bracketed groups and site banners, and after any
     * leading technical tags, so long as an ordinary word is left outside brackets to be it.
     */
    private fun titleStart(text: String, tokens: List<Token>): TitleStart? {
        var position = 0
        var year: Int? = null
        var stripped = false
        while (true) {
            while (position < text.length && (isSeparator(text[position]) || text[position] in Dashes)) position++
            if (position >= text.length || text[position] !in OpenBrackets) break
            val close = matchingClose(text, position) ?: break
            val inside = tokens.filter { it.start > position && it.end <= close }
            val rest = tokens.filter { it.start > close }
            if (rest.none { it.group < 0 && it.text.any(Char::isLetter) && !it.kind.isTag }) break
            val lone = inside.singleOrNull()
            // `(500) Days of Summer`: a bare number in brackets is the title's, unless it is a year.
            if (lone != null && lone.text.all(Char::isDigit) && !lone.isYear) break
            if (lone != null && lone.isYear) year = lone.text.toInt()
            position = close + 1
            stripped = true
        }
        var index = tokens.indexOfFirst { it.start >= position }
        if (index < 0) return null
        while (index < tokens.lastIndex && (tokens[index].kind == Kind.STRONG || tokens[index].isDash) &&
            tokens.drop(index + 1).any { it.text.any(Char::isLetter) && !it.kind.isTag }
        ) index++
        return TitleStart(index, stripped, year)
    }

    private fun matchingClose(text: String, open: Int): Int? {
        var depth = 0
        for (i in open until text.length) {
            when (text[i]) {
                in OpenBrackets -> depth++
                in CloseBrackets -> if (--depth == 0) return i
            }
        }
        return null
    }

    /** True when the token at [index] cannot be part of the title. */
    private fun endsTitle(tokens: List<Token>, index: Int, first: Int, cased: Boolean): Boolean {
        val token = tokens[index]
        if (token.isYear && yearRangeAt(tokens, index)) return true
        // `(WEB 1080p x264)`, `[4K UHDremux]`: a bracket of tags goes whole, its first word too.
        if (token.firstInGroup && token.kind.isTag &&
            tokens.any { it.group == token.group && (it.kind == Kind.STRONG || it.kind == Kind.WEAK_TECH) }
        ) return true
        val next = nextNonDash(tokens, index + 1)
        val following = next?.let(tokens::get)
        return when (token.kind) {
            Kind.STRONG -> true
            Kind.WEAK_TECH -> following == null || following.kind.isTag || following.isYear ||
                (next != null && episodeAt(tokens, next, first, false) != null)
            Kind.WEAK_WORD -> following != null && following.kind.isTag && weakWordEndsTitle(token, following, cased)
            Kind.SUFFIX -> next != null && suffixEndsTitle(token, tokens, next, first, cased)
            Kind.EDITION, Kind.WORD -> editionPhraseEndsTitle(tokens, index, first)
        }
    }

    /**
     * `The Good German 1080p` and `Johnny English 1080p` end in a language's name, so with no year
     * to place the title's end, that name is a title word unless language words follow it
     * (`German DL`, `English Dubbed`, `English Hindi`) or it is written in a release's capitals
     * (`GERMAN`).
     */
    private fun weakWordEndsTitle(token: Token, following: Token, cased: Boolean): Boolean =
        token.core !in TitleLanguages || following.core in Languages || following.core in LanguageCompanions ||
            SubtitleTag.matches(following.core) || (cased && token.text.none(Char::isLowerCase))

    /**
     * A release word ends the title before technical tags. `Web` is also a title word
     * (`Charlotte's Web 1080p`), so it needs a codec after it or a release's capitals: `WEB`.
     */
    private fun suffixEndsTitle(token: Token, tokens: List<Token>, next: Int, first: Int, cased: Boolean): Boolean {
        if (token.core == "web") {
            // Cutting a real title's `Web` costs far more than showing a stray one, so only a
            // name with a case signal can say it is a release word.
            if (!cased || token.text == "Web") return false
        } else {
            if (editionPhraseLength(tokens, next) > 0) return true
            if (episodeAt(tokens, next, first, false) != null) return true
        }
        var i = next
        while (i < tokens.size && tokens[i].isMetadata) {
            if (tokens[i].kind == Kind.STRONG) return true
            i++
        }
        return false
    }

    private fun editionPhraseEndsTitle(tokens: List<Token>, index: Int, first: Int): Boolean {
        val length = editionPhraseLength(tokens, index)
        if (length == 0) return false
        // `The Final Cut (2004)` is a film: the phrase must leave a title before it.
        if ((first until index).none { tokens[it].core !in DanglingArticles }) return false
        val next = nextNonDash(tokens, index + length) ?: return false
        val following = tokens[next]
        return following.kind.isTag || following.isYear || following.core == "dc" ||
            editionPhraseLength(tokens, next) > 0 || episodeAt(tokens, next, first, false) != null
    }

    /** `Extended`, `Director's Cut`, `Special Edition`: how many tokens the phrase at [index] spans. */
    private fun editionPhraseLength(tokens: List<Token>, index: Int): Int {
        val word = tokens[index].core.replace('’', '\'')
        val next = tokens.getOrNull(index + 1)?.core
        return when {
            word in EditionWords -> if (next == "cut" || next == "edition" || next == "version") 2 else 1
            word in EditionLeads && next == "cut" -> 2
            word in EditionNouns && next == "edition" -> 2
            else -> 0
        }
    }

    private fun nextNonDash(tokens: List<Token>, from: Int): Int? =
        (from until tokens.size).firstOrNull { !tokens[it].isDash }

    private fun skipBackDashes(tokens: List<Token>, end: Int, floor: Int): Int {
        var trimmed = end
        while (trimmed > floor + 1 && tokens[trimmed - 1].isDash) trimmed--
        return trimmed
    }

    /** `1993-2004`, `2000 - 2020`: a span of years, which is a collection's, never a title's. */
    private fun yearRangeAt(tokens: List<Token>, index: Int): Boolean {
        val next = tokens.getOrNull(index + 1) ?: return false
        val after = tokens.getOrNull(index + 2)
        return next.isDash && after?.isYear == true && after.text.toInt() > tokens[index].text.toInt()
    }

    /**
     * A four-digit year is the release year, not part of the title, when it is bracketed, when
     * tags follow it, or when it closes a scene-style name. A year right before another year
     * (`Blade Runner 2049 (2017)`) or after a connector (`Class of 1984`) is the title's.
     */
    private fun releaseYearAt(text: String, tokens: List<Token>, index: Int): Boolean {
        val token = tokens[index]
        if (!token.isYear) return false
        if (tokens.getOrNull(index + 1)?.isYear == true) return false
        if (token.group >= 0 && token.onlyInGroup) return true
        if (tokens[index - 1].core in YearTitleConnectors) return false
        // `Movie.2004.DC`: the Director's Cut abbreviation only ever follows the year.
        if (tokens.getOrNull(index + 1)?.core == "dc") return true
        val laterTag = (index + 1 until tokens.size).any { tokens[it].kind.isTag || editionPhraseLength(tokens, it) > 0 }
        if (laterTag) return true
        return index == tokens.lastIndex &&
            text.substring(0, token.start).containsSceneSeparator() &&
            token.text.toInt() <= BareYearCeiling
    }

    /** `Movie.Imax.2018.1080p`: a year after the cut counts only where tags surround it. */
    private fun yearAfterTitleAt(tokens: List<Token>, index: Int, cut: Int): Boolean {
        val token = tokens[index]
        if (!token.isYear || tokens.getOrNull(index + 1)?.isYear == true) return false
        if (yearRangeAt(tokens, index)) return false
        if (index == cut || (token.group >= 0 && token.onlyInGroup)) return true
        val previous = tokens[index - 1]
        return previous.kind.isTag || previous.isDash || previous.core in EditionTails
    }

    /** `Show.2024.01.15.1080p`: a daily show's air date, only when tags prove the release. */
    private fun dateAt(tokens: List<Token>, index: Int): Boolean {
        if (index + 3 > tokens.lastIndex) return false
        if (!tokens[index].isYear) return false
        val month = tokens[index + 1].text.takeIf { it.length == 2 }?.toIntOrNull() ?: return false
        val day = tokens[index + 2].text.takeIf { it.length == 2 }?.toIntOrNull() ?: return false
        return month in 1..12 && day in 1..31 && tokens[index + 3].kind.isTag
    }

    private fun dateTag(tokens: List<Token>, index: Int): String =
        "${tokens[index].text}-${tokens[index + 1].text}-${tokens[index + 2].text}"

    private fun episodeAt(tokens: List<Token>, index: Int, first: Int, strippedGroup: Boolean): Episode? {
        val token = tokens[index]
        val core = token.core
        val head = core.substringBefore('-')

        (SeasonEpisode.matchEntire(core) ?: SeasonEpisode.matchEntire(head))?.let { match ->
            val last = Digits.findAll(match.groupValues[3]).lastOrNull()?.value?.toInt()
            return Episode(index, index + 1, match.groupValues[1].toInt(), match.groupValues[2].toInt(), lastEpisode = last)
        }
        SeasonRange.matchEntire(core)?.let { match ->
            return Episode(index, index + 1, match.groupValues[1].toInt(), null, lastSeason = match.groupValues[2].toInt())
        }
        // `4x4 (2019)` is a film; a cross marker only counts after the title has begun.
        if (index > first) {
            (CrossEpisode.matchEntire(core) ?: CrossEpisode.matchEntire(head))?.let { match ->
                return Episode(index, index + 1, match.groupValues[1].toInt(), match.groupValues[2].toInt())
            }
        }
        seasonAt(tokens, index)?.let { (season, length) ->
            val after = index + length
            val numbered = nextNonDash(tokens, after)
            numbered?.let { episodeNumberAt(tokens, it, afterSeason = true) }?.let { (episode, last, end) ->
                return Episode(index, end, season, episode, lastEpisode = last)
            }
            animeEpisodeAt(tokens, after, strippedGroup)?.let { (episode, end) ->
                return Episode(index, end, season, episode)
            }
            val following = numbered?.let(tokens::get)
            if (following == null || following.kind.isTag) return Episode(index, after, season, null)
            return null
        }
        episodeNumberAt(tokens, index)?.let { (episode, last, end) ->
            return Episode(index, end, null, episode, lastEpisode = last)
        }
        if (token.isDash) {
            animeEpisodeAt(tokens, index, strippedGroup)?.let { (episode, end) ->
                return Episode(index, end, null, episode)
            }
        }
        return null
    }

    /** `S2`, `Season 2`, `Season.02`, `2nd Season`, `Temporada 2`: the season and the tokens it spans. */
    private fun seasonAt(tokens: List<Token>, index: Int): Pair<Int, Int>? {
        val core = tokens[index].core
        SeasonOnly.matchEntire(core)?.let { return it.groupValues[1].toInt() to 1 }
        val next = tokens.getOrNull(index + 1)?.core ?: return null
        if (core in SeasonWords && next.length <= 2 && next.all(Char::isDigit)) return next.toInt() to 2
        Ordinal.matchEntire(core)?.let { if (next in SeasonWords) return it.groupValues[1].toInt() to 2 }
        return null
    }

    /**
     * `E05`, `EP05`, `Episode 5`, `Ep.5`, `Episode 121-125`: the episode, the last one, the end.
     * A spelled-out `Episode 4` with more title after it is a film's (`Star Wars Episode 4 A
     * New Hope`) unless a season led it.
     */
    private fun episodeNumberAt(tokens: List<Token>, index: Int, afterSeason: Boolean = false): Triple<Int, Int?, Int>? {
        val token = tokens.getOrNull(index) ?: return null
        EpisodeOnly.matchEntire(token.core)?.let { return Triple(it.groupValues[1].toInt(), null, index + 1) }
        val next = tokens.getOrNull(index + 1)?.core ?: return null
        // A lone `E` is an episode only after a season (`S01.E.01`); `U.N.C.L.E.2015` is a title.
        if (token.core in EpisodeWords || (afterSeason && token.core == "e")) {
            EpisodeSpan.matchEntire(next)?.let { match ->
                val after = tokens.getOrNull(index + 2)
                if (!afterSeason && after != null && !after.isMetadata && after.group < 0) return null
                return Triple(match.groupValues[1].toInt(), match.groupValues[2].toIntOrNull(), index + 2)
            }
        }
        return null
    }

    /**
     * `[Group] Show - 01 [1080p]`: a dash and a bare number. An episode only where tags or the
     * end of the name follow, and where a fansub group led the name, the number is
     * zero-padded or tags follow; `Rocky - 2` is a title.
     */
    private fun animeEpisodeAt(tokens: List<Token>, index: Int, strippedGroup: Boolean): Pair<Int, Int>? {
        if (tokens.getOrNull(index)?.isDash != true) return null
        val number = tokens.getOrNull(index + 1) ?: return null
        val match = AnimeEpisode.matchEntire(number.core) ?: return null
        if (number.isYear) return null
        val following = tokens.getOrNull(index + 2)
        val tagsFollow = following != null && (following.kind.isTag || following.group >= 0)
        if (following != null && !tagsFollow) return null
        val digits = match.groupValues[1]
        val padded = digits.length >= 2 && digits.startsWith('0')
        if (!(strippedGroup || padded || tagsFollow)) return null
        return digits.toInt() to index + 2
    }

    private fun titleText(text: String, tokens: List<Token>, start: TitleStart, end: Int, cut: Boolean): String {
        if (end <= start.index) return ""
        val from = tokens[start.index].charStart
        var last = end
        // `[Group] Title [ABCD1234]`: a fansub name's trailing brackets are the group's, not the title's.
        if (!cut && start.strippedGroup) {
            while (last - 1 > start.index && tokens[last - 1].group >= 0) last--
        }
        val to = when {
            last >= tokens.size -> text.length
            last < end -> tokens[last].charStart
            else -> cutPosition(tokens, last)
        }
        if (to <= from) return ""
        val raw = text.substring(from, to).trim { isSeparator(it) || it in Dashes }
        var cleaned = readableSeparators(balanceBrackets(raw))
            .trim { it.isWhitespace() || it in TitleEdgePunctuation }
            .cleanSpacing()
        if (cut) cleaned = dropDanglingArticle(cleaned)
        return titleCaseIfLowercase(cleaned)
    }

    /** A tag inside a bracket whose earlier words are tags too takes the whole bracket with it. */
    private fun cutPosition(tokens: List<Token>, index: Int): Int {
        val token = tokens[index]
        if (token.group < 0 || token.firstInGroup) return token.charStart
        val groupFirst = tokens.indexOfFirst { it.group == token.group }
        return if ((groupFirst until index).all { tokens[it].isMetadata }) tokens[groupFirst].charStart else token.start
    }

    /** `Game of Thrones - The Complete Season 3`: the cut left `The` with nothing to lead. */
    private fun dropDanglingArticle(title: String): String {
        val space = title.lastIndexOf(' ')
        if (space <= 0) return title
        val lastWord = title.substring(space + 1).lowercase(Locale.ROOT)
        if (lastWord !in DanglingArticles) return title
        return title.substring(0, space).trim { it.isWhitespace() || it in TitleEdgePunctuation }.ifEmpty { title }
    }

    /** Drops brackets the cut left open or closed, and pairs left empty. */
    private fun balanceBrackets(text: String): String {
        val keep = BooleanArray(text.length) { true }
        val stack = ArrayList<Int>()
        text.forEachIndexed { i, char ->
            when (char) {
                in OpenBrackets -> stack.add(i)
                in CloseBrackets -> if (stack.isEmpty()) {
                    keep[i] = false
                } else {
                    val open = stack.removeAt(stack.lastIndex)
                    if (text.substring(open + 1, i).isBlank()) {
                        keep[open] = false
                        keep[i] = false
                    }
                }
            }
        }
        stack.forEach { keep[it] = false }
        return text.filterIndexed { i, _ -> keep[i] }
    }

    /**
     * Dots and underscores between words become spaces. A run of single letters keeps its dots
     * (`S.H.I.E.L.D.`, `L.A.`), a dot between digits stays (`1.11`), and so does a dot a space
     * follows (`Mr. Nobody`).
     */
    private fun readableSeparators(text: String): String {
        val underscored = text.replace('_', ' ')
        val pieces = underscored.split('.')
        if (pieces.size == 1) return underscored
        val out = StringBuilder()
        var i = 0
        while (i < pieces.size) {
            val piece = pieces[i]
            if (isInitial(piece) && i + 1 < pieces.size && isInitial(pieces[i + 1])) {
                var j = i
                while (j < pieces.size && isInitial(pieces[j])) j++
                if (out.isNotEmpty() && !out.last().isWhitespace()) out.append(' ')
                out.append(pieces.subList(i, j).joinToString(".")).append('.')
                i = j
                if (i < pieces.size && pieces[i].isNotEmpty() && !pieces[i].first().isWhitespace()) out.append(' ')
                continue
            }
            if (i > 0) {
                val previous = pieces[i - 1]
                val keepDot = (piece.isEmpty() && i == pieces.lastIndex) ||
                    piece.firstOrNull()?.isWhitespace() == true ||
                    (previous.lastOrNull()?.isDigit() == true && piece.firstOrNull()?.isDigit() == true)
                if (out.isNotEmpty() && !out.last().isWhitespace() && out.last() != '.') {
                    out.append(if (keepDot) '.' else ' ')
                }
            }
            out.append(piece)
            i++
        }
        return out.toString()
    }

    private fun isInitial(piece: String): Boolean = piece.length == 1 && piece[0].isLetter()

    /** `sons.of.anarchy` reads `Sons of Anarchy`; any capital at all means the name chose its case. */
    private fun titleCaseIfLowercase(title: String): String {
        if (title.none { it in 'a'..'z' } || title.any(Char::isUpperCase)) return title
        val words = title.split(' ')
        return words.mapIndexed { i, word ->
            if (i > 0 && i < words.lastIndex && word in SmallWords) {
                word
            } else {
                word.split('-').joinToString("-") { part ->
                    part.replaceFirstChar { if (it in 'a'..'z') it.titlecaseChar() else it }
                }
            }
        }.joinToString(" ")
    }

    private fun removeFinalVideoExtension(name: String): String {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.lastIndex) return name
        return if (name.substring(dot + 1).lowercase(Locale.ROOT) in VideoExtensions) name.substring(0, dot) else name
    }

    private fun isOpaque(base: String): Boolean = OpaquePatterns.any { it.matches(base) }

    private fun editionOf(tokens: List<String>): VideoEdition? {
        val words = tokens.filter(String::isNotEmpty)
        val joined = words.joinToString(" ").replace("’", "'")
        val lead = words.firstOrNull()
        return when {
            lead == "dc" || "director's cut" in joined || "directors cut" in joined ||
                "director cut" in joined -> VideoEdition.DIRECTORS_CUT
            "extended cut" in joined || lead == "extended" -> VideoEdition.EXTENDED_CUT
            "final cut" in joined -> VideoEdition.FINAL_CUT
            "special edition" in joined -> VideoEdition.SPECIAL_EDITION
            "ultimate edition" in joined -> VideoEdition.ULTIMATE_EDITION
            "collector's edition" in joined || "collectors edition" in joined -> VideoEdition.COLLECTORS_EDITION
            "theatrical cut" in joined || lead == "theatrical" -> VideoEdition.THEATRICAL_CUT
            "imax edition" in joined || lead == "imax" -> VideoEdition.IMAX_EDITION
            lead == "unrated" -> VideoEdition.UNRATED
            lead == "redux" -> VideoEdition.REDUX
            else -> null
        }
    }

    private fun kindOf(core: String, aloneInBrackets: Boolean): Kind {
        simpleKind(core)?.let { return it }
        if (aloneInBrackets && Crc32.matches(core) && core.any(Char::isDigit) && core.any(Char::isLetter)) {
            return Kind.STRONG
        }
        if ('-' in core) {
            val parts = core.split('-').filter(String::isNotEmpty)
            if (parts.size > 1) {
                if (simpleKind(parts[0]) == Kind.STRONG) return Kind.STRONG
                if (parts.all { simpleKind(it)?.isTag == true || it in CompoundParts }) return Kind.STRONG
            }
        }
        return Kind.WORD
    }

    private fun simpleKind(core: String): Kind? = when {
        core in StrongTags || StrongPatterns.any { it.matches(core) } -> Kind.STRONG
        core in WeakTechTags || WeakTechPatterns.any { it.matches(core) } -> Kind.WEAK_TECH
        core in WeakWordTags || core in Languages || SubtitleTag.matches(core) -> Kind.WEAK_WORD
        core in SuffixTags -> Kind.SUFFIX
        core in EditionWords -> Kind.EDITION
        else -> null
    }

    private fun isYearText(text: String): Boolean =
        text.length == 4 && text.all { it in '0'..'9' } && text.toInt() in EarliestYear..LatestYear

    private fun isSeparator(char: Char): Boolean =
        char.isWhitespace() || char == '.' || char == '_' || char == ',' || char == '★' || char == '☆' || char == '|'

    private fun String.containsSceneSeparator(): Boolean = any { it == '.' || it == '_' }

    private fun String.cleanSpacing(): String = trim().replace(WhitespaceRun, " ")

    // Vocabulary ----------------------------------------------------------------------------
    // Gathered from the release-name rules of Radarr, Sonarr and parse-torrent-title and their
    // test corpora; VideoNamesCorpusTest holds the names that prove each entry.

    private const val EarliestYear = 1870

    /** Past any real release year for a decade yet, and short of `Blade Runner 2049`. */
    private const val LatestYear = 2039

    /** A bare trailing year with no tags after it only counts up to here. */
    private const val BareYearCeiling = 2035

    private val OpenBrackets = setOf('[', '(', '{', '【', '「', '『', '〔', '（', '［', '<')
    private val CloseBrackets = setOf(']', ')', '}', '】', '」', '』', '〕', '）', '］', '>')
    private val Dashes = setOf('-', '–', '—')
    private const val TitleEdgePunctuation = "-–—:;,~/|*=#"

    private val WhitespaceRun = Regex("\\s+")
    private val SceneSeparatorRun = Regex("[._\\s]+")
    private val Digits = Regex("\\d+")
    private val SeasonEpisode = Regex("^s(\\d{1,4})[ ._-]?ep?(\\d{1,4})[a-d]?((?:-?ep?\\d{1,4}|-\\d{1,4})*)(?:v\\d)?$")
    private val SeasonRange = Regex("^s(\\d{1,2})-s?(\\d{1,2})$")
    private val CrossEpisode = Regex("^(\\d{1,2})x(\\d{1,3})$")
    private val SeasonOnly = Regex("^(?:s|season)(\\d{1,4})$")
    private val EpisodeOnly = Regex("^(?:e|ep|episode)(\\d{1,4})(?:v\\d)?$")
    private val EpisodeSpan = Regex("^(\\d{1,4})(?:-(\\d{1,4}))?$")
    private val AnimeEpisode = Regex("^(\\d{1,4})(?:v\\d)?$")
    private val Ordinal = Regex("^(\\d{1,2})(?:st|nd|rd|th)$")
    private val Crc32 = Regex("^[0-9a-f]{8}$")
    private val SubtitleTag = Regex("^[a-z]{2,4}(?:subs?|dubs?)$")
    private val EpisodeWords = setOf("episode", "ep", "episodio", "episodes")
    private val SeasonWords = setOf("season", "saison", "temporada", "staffel", "stagione", "seizoen", "sezon")

    private val Respellings = listOf(
        Regex("(?i)(?<![\\p{L}\\p{N}])([hx])[ ._](26[456])(?!\\p{N})") to "$1$2",
        Regex("(?i)(?<![\\p{L}\\p{N}])(8|10|12)[ ._-]bits?(?![\\p{L}\\p{N}])") to "$1bit",
        Regex("(?i)(?<![\\p{L}\\p{N}])web[ ._-](dl|rip|dlrip)(?![\\p{L}\\p{N}])") to "WEB-$1",
        Regex("(?i)(?<![\\p{L}\\p{N}])blu[ ._-]ray(?![\\p{L}\\p{N}])") to "BluRay",
        Regex("(?i)(?<![\\p{L}\\p{N}])dolby[ ._-]vision(?![\\p{L}\\p{N}])") to "DolbyVision",
        Regex("(?i)(?<![\\p{L}\\p{N}])hdr[ ._-]?10[ ._-]?(?:\\+|plus)(?![\\p{L}\\p{N}])") to "HDR10plus",
        Regex("(?i)(?<![\\p{L}\\p{N}])dts[ ._-](hd|x|ma|es)(?![\\p{L}\\p{N}])") to "DTS-$1",
        Regex("(?i)(?<![\\p{L}\\p{N}])true[ ._-]hd(?![\\p{L}\\p{N}])") to "TrueHD",
        // `2.5GB`, `23.976fps`, `5.1`: a decimal point would split them into a bare number. In
        // `Title.2019.5.1` the dot before is a separator, but in `Vol.1.5.1` it is part of a number.
        Regex("(?i)(?<![\\p{L}\\p{N}])(\\d{1,3})[.,](\\d+) ?(gb|mb|gib|mib|tb|fps|kbps|mbps)(?![\\p{L}\\p{N}])") to "$1p$2$3",
        Regex("(?<![\\p{L}\\p{N}]|\\b\\p{N}{1,2}\\.)([5-7])\\.1(?:ch)?(?![\\p{L}\\p{N}]|\\.\\d)") to "$1p1ch",
    )

    /** Domains seen on torrent and streaming-site banners; no English word is among them. */
    private const val Tlds = "com|org|net|info|biz|ws|cc|tv|xyz|top|pw|club|site|online|live|world|lol|mx|ag|" +
        "se|nu|io|phd|pics|cam|ru|uk|tc|cd|li|ch|st|sx|gg|la|tk|eu|cx|ms|fm|cz|sk|pl|nl|de|fr|" +
        "unblocked|onl|vip|sbs|guru|bid|ninja|rocks|rodeo|tel|movie|movies|film|stream|download"

    /** `www.Site.org - `, `[ www.Site.cd ] -`, `【... www.Site.com】`, `Site.org - `, `www Site tel - `. */
    private val SitePrefixes = listOf(
        Regex("(?i)^\\s*[\\[(【{]?\\s*w{2,3}[.,][^\\s\\]】)}]+\\s*[\\])】}]?[\\s_.\\-–]*"),
        Regex("(?i)^\\s*[\\[(【{][^\\]】)}]*(?:www[.,]|[a-z0-9-]\\.(?:$Tlds)(?![a-z0-9]))[^\\]】)}]*[\\])】}][\\s_.\\-–]*"),
        Regex("(?i)^\\s*[a-z0-9-]{3,}\\.(?:$Tlds)\\s+[-–]\\s*"),
        Regex("(?i)^\\s*www\\s+[a-z0-9-]+\\s+[a-z]{2,6}\\s+[-–]\\s*"),
    )

    private val StrongTags = setOf(
        // Sources
        "bluray", "blu-ray", "bdrip", "bd-rip", "brrip", "br-rip", "bdremux", "bdmv", "bd25", "bd50", "bd66",
        "bd100", "uhdrip", "uhd-rip", "uhdbd", "uhdremux", "remux", "webrip", "web-rip", "webdl", "web-dl",
        "web-dlrip", "webdlrip", "webcap", "hdrip", "hd-rip", "dvdrip", "dvd-rip", "dvdscr", "dvdscreener",
        "dvd5", "dvd9", "dvdr", "dvd-r", "hdtv", "hdtvrip", "pdtv", "sdtv", "dsr", "dsrip", "dthrip",
        "dvbrip", "satrip", "tvrip", "vhsrip", "hdcam", "camrip", "cam-rip", "hdts", "hdtc", "telesync",
        "telecine", "predvd", "pre-dvd", "predvdrip", "ppvrip", "vodrip", "hddvd", "hd-dvd",
        // Video
        "x264", "x265", "x266", "h264", "h265", "h266", "hevc", "avc", "av1", "xvid", "divx", "vp9", "vc1",
        "vc-1", "mpeg2", "mpeg-2", "mpeg4", "hi10", "hi10p", "hdr10", "hdr10+", "hdr10plus", "hdr10p",
        "dovi", "dolbyvision",
        // Audio
        "aac", "aac-lc", "he-aac", "qaac", "ac3", "eac3", "e-ac3", "e-ac-3", "ddp", "dd+", "dts", "dts-hd",
        "dtshd", "dts-hdma", "dts-x", "dtsx", "dts-ma", "dts-es", "truehd", "flac", "lpcm", "pcm",
        "mp3",
        // Streaming services
        "amzn", "dsnp", "dsny", "hmax", "atvp", "aptv", "pcok", "nflx",
        // Release flags and subtitles
        "repack", "rerip", "readnfo", "nfofix", "dirfix", "nfo", "esub", "esubs", "msub", "msubs",
        "multisub", "multisubs", "multi-sub", "multi-subs", "hardsub", "hardsubs", "softsub", "softsubs",
        "half-sbs", "hsbs", "full-sbs", "fsbs", "half-ou", "hou",
        // Containers and well-known release sources
        "mkv", "mp4", "m4v", "yts", "yify", "rarbg", "eztv", "ettv", "tgx", "rartv",
        "galaxyrg", "galaxytv", "mkvcage", "pahe", "qxr", "tigole", "psarips", "ytsmx",
    )

    private val StrongPatterns = listOf(
        Regex("^\\d{3,4}[pi](?:\\d{2})?$"),
        Regex("^\\d{3,4}x\\d{3,4}p?$"),
        Regex("^(?:8|10|12)bits?$"),
        Regex("^(?:x26[456]|h26[456]|hevc|avc|av1)-?(?:8|10|12)(?:bits?)?$"),
        Regex("^q?(?:aac|ddp?|dd\\+|e?ac3|dts|truehd|atmos|flac|opus|lpcm|pcm|mp3)\\d(?:[.]\\d)?(?:ch)?$"),
        Regex("^q?(?:aac|flac|ac3|eac3|dts|opus|truehd|lpcm|pcm|mp3)x\\d$"),
        Regex("^\\d{1,2}(?:p\\d)?ch$"),
        Regex("^\\d+(?:p\\d+)?(?:mb|gb|mib|gib|tb)$"),
        Regex("^\\d{2,3}(?:p\\d+)?fps$"),
        Regex("^\\d+(?:p\\d+)?(?:kbps|mbps)$"),
    )

    private val WeakTechTags = setOf(
        "4k", "8k", "uhd", "fhd", "qhd", "hd", "hdr", "sdr", "hlg", "dv", "bd", "dvd", "hc", "hq", "ws",
        "r5", "r6", "vfr",
    )

    /** `v2`, a re-release's version; `R2J`, a disc region. */
    private val WeakTechPatterns = listOf(Regex("^v\\d$"), Regex("^r\\dj?$"))

    private val WeakWordTags = setOf(
        "multi", "dual", "audio", "dub", "dubbed", "sub", "subs", "subbed", "subtitled", "subtitles",
        "vostfr", "vost", "vosten", "vf", "vff", "vfq", "vfi", "vf2", "truefrench", "dl", "3d", "cam", "ts",
        "tc", "scr", "screener", "ppv", "opus", "hulu", "nf", "sd", "org", "auds", "aud", "clean",
        "uncensored", "dd", "psa", "pal", "ntsc", "atmos", "torrent", "avi",
    )

    private val Languages = setOf(
        "english", "eng", "hindi", "hin", "tamil", "telugu", "malayalam", "kannada", "bengali", "punjabi",
        "marathi", "gujarati", "urdu", "french", "fra", "fre", "german", "ger", "deutsch", "italian", "ita",
        "spanish", "spa", "esp", "castellano", "latino", "portuguese", "brazilian", "russian", "rus",
        "ukrainian", "ukr", "polish", "czech", "hungarian", "romanian", "turkish", "greek", "arabic", "hebrew",
        "persian", "farsi", "japanese", "jpn", "korean", "kor", "chinese", "chs", "cht", "mandarin",
        "cantonese", "thai", "vietnamese", "indonesian", "malay", "filipino", "tagalog", "dutch", "flemish",
        "swedish", "danish", "norwegian", "finnish", "icelandic", "nordic",
    )

    /** Release words that follow a language: `German DL`, `English Dubbed`, `Hindi Dual Audio`. */
    private val LanguageCompanions = setOf(
        "dl", "dual", "multi", "audio", "dub", "dubbed", "sub", "subs", "subbed", "subtitled", "subtitles",
        "vostfr", "vost", "vosten", "vf", "vff", "vfq", "vfi", "vf2", "truefrench", "auds", "aud", "version",
    )

    /** Language names that also end real titles; codes such as `ger` or `ita` never do. */
    private val TitleLanguages = setOf(
        "english", "french", "german", "italian", "spanish", "portuguese", "brazilian", "russian",
        "ukrainian", "polish", "czech", "hungarian", "romanian", "turkish", "greek", "arabic", "hebrew",
        "persian", "japanese", "korean", "chinese", "mandarin", "cantonese", "thai", "vietnamese",
        "indonesian", "malay", "filipino", "dutch", "flemish", "swedish", "danish", "norwegian", "finnish",
        "icelandic", "nordic",
    )

    private val SuffixTags = setOf(
        "web", "proper", "internal", "limited", "complete", "retail", "festival", "sample", "extras",
        "hybrid", "remastered", "remaster", "restored", "custom", "fixed", "converted", "upscaled",
        "colorized", "docu", "rip", "integral", "real",
    )

    private val EditionWords = setOf("extended", "unrated", "uncut", "theatrical", "imax", "redux", "recut")
    private val EditionLeads = setOf("director's", "directors", "director", "final")
    private val EditionNouns = setOf("special", "ultimate", "collector's", "collectors", "anniversary")
    private val CompoundParts = setOf("dl", "rip", "hd", "ma", "lc", "he", "x", "audio", "es")
    private val OpaquePatterns = listOf(
        Regex("(?i)^(?:img|vid|pxl|mvimg)[-_ ]?\\d{6,}.*$"),
        Regex("(?i)^(?:img|dsc|dscf|dscn|mvimg)[-_ ]?\\d{3,6}(?:[-_ ].*)?$"),
        Regex("(?i)^vid[-_]\\d{8}[-_]wa\\d{4,}.*$"),
        Regex("^\\d{8}[-_]\\d{6}(?:[-_]\\d+)?$"),
        Regex("(?i)^screen[-_ ]?recording[-_ ].*\\d{6,}.*$"),
        Regex("(?i)^(?:generator[-_ ]?created[-_ ]?video|generated[-_ ]?video|ai[-_ ]?video)(?:[-_ ].*)?$"),
        Regex("(?i)^[a-z0-9]+[-_]generated[-_]video[-_][a-z0-9]{6,}$"),
        Regex("(?i)^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$"),
        Regex("(?i)^[0-9a-f]{20,}$"),
    )

    private val UnsafeFormatCodePoints = setOf(
        0x00AD, 0x061C, 0x200B, 0x200E, 0x200F, 0x202A, 0x202B, 0x202C, 0x202D,
        0x202E, 0x2060, 0x2066, 0x2067, 0x2068, 0x2069, 0x206A, 0x206B, 0x206C,
        0x206D, 0x206E, 0x206F, 0xFEFF, 0xFFF9, 0xFFFA, 0xFFFB,
    )
    private val YearTitleConnectors = setOf("of", "in", "from", "since", "until", "before", "after", "to")
    private val DanglingArticles = setOf("the", "a", "an")
    private val EditionTails = setOf("cut", "edition", "version")
    private val SmallWords = setOf(
        "a", "an", "and", "as", "at", "but", "by", "for", "from", "in", "into", "nor", "of", "on", "or",
        "the", "to", "vs", "with",
    )
}
