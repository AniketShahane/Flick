package com.flick.sender.logs.upload

/** A device report's `== <name>` sections (logs-channel.md §3), as a batch reads a TV's copy. */
internal object ReportSections {
    private val HEADER = Regex("== ([a-z][a-z0-9_]{0,31})")

    fun parse(report: String): List<BatchSection> {
        val sections = ArrayList<BatchSection>()
        var name: String? = null
        var lines = ArrayList<String>()
        for (line in report.lineSequence()) {
            val header = HEADER.matchEntire(line)
            if (header != null) {
                name?.let { sections += BatchSection(it, lines.dropLastWhile(String::isEmpty).asSequence()) }
                name = header.groupValues[1]
                lines = ArrayList()
            } else if (name != null) {
                lines += line
            }
        }
        name?.let { sections += BatchSection(it, lines.dropLastWhile(String::isEmpty).asSequence()) }
        return sections
    }
}
