package com.flick.sender.logs

/**
 * Logs contract §8, applied to the whole shared file in its order: GitHub tokens (log-upload
 * contract §5, first), names, URLs, IPv4, IPv6 / MAC / email, paths, media tokens.
 */
internal class LogMasker(names: Map<String, Int>, former: Collection<String> = emptyList()) {

    // Longest first, so a name that contains another is replaced whole. A name no paired TV
    // carries now has no number to give, so it reads as [FORMER].
    private val names: List<Pair<String, String>> = (
        names.entries.map { it.key to "TV ${it.value}" } + former.filter { it !in names }.map { it to FORMER }
        )
        .filter { it.first.length >= MIN_NAME }
        .sortedByDescending { it.first.length }

    fun mask(text: String): String {
        var out = GITHUB_TOKEN.replace(text, "<token>")
        for ((name, label) in names) out = replaceName(out, name, label)
        out = URL.replace(out) { match ->
            match.groupValues[1] + match.groupValues[2] + "://" + authority(match.groupValues[3])
        }
        out = IPV4.replace(out) { match -> "*.*.${match.groupValues[3]}.${match.groupValues[4]}" }
        out = IPV6_CANDIDATE.replace(out, ::ipv6)
        out = MAC.replace(out, "<mac>")
        out = maskEmails(out)
        out = PATH.replace(out, "<path>")
        out = MEDIA_TOKEN.replace(out, "/v/<token>")
        return out
    }

    /** Exact and case-sensitive, but never inside a longer word: "Den" leaves "Denied" alone. */
    private fun replaceName(text: String, name: String, label: String): String {
        val out = StringBuilder(text.length)
        var from = 0
        while (true) {
            val at = text.indexOf(name, from)
            if (at < 0) break
            val end = at + name.length
            val before = if (at > 0) text[at - 1] else ' '
            val after = if (end < text.length) text[end] else ' '
            if (before.isLetterOrDigit() || after.isLetterOrDigit()) {
                out.append(text, from, at + 1)
                from = at + 1
                continue
            }
            out.append(text, from, at).append(label)
            from = end
        }
        out.append(text, from, text.length)
        return out.toString()
    }

    /**
     * `local@domain` where the domain is dot-separated labels ending in two or more letters, as
     * a regex would take it but scanned by hand: a repeated group over a long dotted run
     * overflows the JVM regex engine's stack.
     */
    private fun maskEmails(text: String): String {
        val out = StringBuilder(text.length)
        var copied = 0
        var from = 0
        while (from < text.length) {
            val local = EMAIL_LOCAL.find(text, from) ?: break
            val domainStart = local.range.last + 1
            val end = emailDomainEnd(text, domainStart)
            if (end < 0) {
                from = domainStart
                continue
            }
            out.append(text, copied, local.range.first).append("<email>")
            copied = end
            from = end
        }
        out.append(text, copied, text.length)
        return out.toString()
    }

    /** The end of the longest valid domain starting at [start], or -1. */
    private fun emailDomainEnd(text: String, start: Int): Int {
        if (start >= text.length || !domainLabelChar(text[start])) return -1
        var best = -1
        var i = start + 1
        while (i < text.length) {
            val c = text[i]
            if (c == '.') {
                if (text[i - 1] == '.') break
                var j = i + 1
                while (j < text.length && asciiLetter(text[j])) j++
                if (j - i - 1 >= 2) best = j
            } else if (!domainLabelChar(c)) {
                break
            }
            i++
        }
        return best
    }

    private fun asciiLetter(c: Char) = c in 'A'..'Z' || c in 'a'..'z'

    private fun domainLabelChar(c: Char) = asciiLetter(c) || c in '0'..'9' || c == '-'

    /** `host[:port]` only: user info goes. */
    private fun authority(raw: String): String = raw.substringAfterLast('@')

    private fun ipv6(match: MatchResult): String {
        var candidate = match.groupValues[1]
        val zone = match.groupValues[2]
        var trailing = ""
        if (candidate.endsWith(':') && !candidate.endsWith("::")) {
            candidate = candidate.dropLast(1)
            trailing = ":"
        }
        return if (validIpv6(candidate)) "<ipv6>$trailing" else match.value
    }

    companion object {
        const val MIN_NAME = 3
        const val FORMER = "TV (former)"

        private val GITHUB_TOKEN = Regex("""github_pat_[A-Za-z0-9_]{20,}|gh[pousr]_[A-Za-z0-9]{30,}""")

        private const val OCTET = "(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])"

        // Anchored only where a scheme run begins, never at each `.` inside one: `\b` there
        // rescans the rest of the run from every dot, quadratic on long dotted text.
        private val URL = Regex("""(?<![A-Za-z0-9+.\-])([0-9+.\-]*+)([A-Za-z][A-Za-z0-9+.\-]*)://([^/?#\s"'<>`]*)[^\s"'<>`]*""")

        private val IPV4 = Regex("""(?<![0-9])(?<![0-9]\.)$OCTET\.$OCTET\.$OCTET\.$OCTET(?![0-9])(?!\.[0-9])""")

        private val IPV6_CANDIDATE = Regex("""(?<![0-9A-Za-z:.])([0-9A-Fa-f:]{2,40})(%[0-9A-Za-z_.\-]+)?(?![0-9A-Za-z])""")

        private val MAC = Regex("""(?<![0-9A-Fa-f:\-])(?:[0-9A-Fa-f]{2}([:\-]))(?:[0-9A-Fa-f]{2}\1){4}[0-9A-Fa-f]{2}(?![0-9A-Fa-f:\-])""")

        private val EMAIL_LOCAL = Regex("""(?<![A-Za-z0-9._%+\-])[A-Za-z0-9._%+\-]+@""")

        private val PATH = Regex("""(?<![A-Za-z0-9_.\-~/])(?:/storage/|/sdcard/|/mnt/media_rw/|/mnt/user/|/data/user/|/data/data/)[^"'\r\n]*""")

        private val MEDIA_TOKEN = Regex("""/v/[A-Za-z0-9_\-]+""")

        /** Eight groups, or fewer around exactly one `::`; each group 1–4 hex digits; at least one digit. */
        fun validIpv6(text: String): Boolean {
            if (text.none { it.isLetterOrDigit() }) return false
            val doubles = text.windowed(2).count { it == "::" }
            if (text.contains(":::")) return false
            return if (doubles == 0) {
                val groups = text.split(':')
                groups.size == 8 && groups.all(::hexGroup)
            } else if (doubles == 1) {
                val (head, tail) = text.split("::", limit = 2)
                val left = if (head.isEmpty()) emptyList() else head.split(':')
                val right = if (tail.isEmpty()) emptyList() else tail.split(':')
                left.size + right.size <= 7 && (left + right).all(::hexGroup)
            } else {
                false
            }
        }

        private fun hexGroup(group: String): Boolean =
            group.length in 1..4 && group.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    }
}
