package com.flick.sender.logs.upload

/** A device report's `== <name>` sections (logs-channel.md §3), as a batch reads a TV's copy. */
internal object ReportSections {
    private val HEADER = Regex("== ([a-z][a-z0-9_]{0,31})")
    private val UNAVAILABLE = Regex("""\(unavailable: (.*)\)""")

    fun parse(report: String): List<BatchSection> {
        val sections = ArrayList<BatchSection>()
        var name: String? = null
        var lines = ArrayList<String>()
        fun close() {
            val section = name ?: return
            val body = lines.dropLastWhile(String::isEmpty)
            // The report's own "nothing here" lines carry no stamp, so a cursor would hide
            // them; they become what the section is, not one of its lines.
            val why = body.singleOrNull()?.let { UNAVAILABLE.matchEntire(it) }?.groupValues?.get(1)
            sections += when {
                why != null -> BatchSection(section, emptySequence(), unavailable = why)
                body == listOf("(none)") -> BatchSection(section, emptySequence())
                else -> BatchSection(section, body.asSequence())
            }
        }
        for (line in report.lineSequence()) {
            val header = HEADER.matchEntire(line)
            if (header != null) {
                close()
                name = header.groupValues[1]
                lines = ArrayList()
            } else if (name != null) {
                lines += line
            }
        }
        close()
        return sections
    }
}
