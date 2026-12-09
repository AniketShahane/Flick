package com.flick.sender.logs

import java.nio.charset.StandardCharsets

/**
 * One device's logs as one text block (contract §3): `snapshot`, `journal`, `log`, `exits`,
 * `system`, each under a `== <name>` line, at most [MAX_BYTES] of UTF-8 in all.
 */
internal object DeviceReport {

    const val MAX_BYTES = 4 * 1024 * 1024

    /**
     * A section's lines, or why it has none. [oldestFirst] says which end is oldest, and so
     * which end a cut takes lines from.
     */
    class Section(
        val name: String,
        val lines: List<String>,
        val unavailable: String? = null,
        val oldestFirst: Boolean = true,
    )

    fun build(sections: List<Section>, maxBytes: Int = MAX_BYTES): String {
        val bodies = sections.map { section ->
            when {
                section.unavailable != null -> listOf("(unavailable: ${section.unavailable})")
                section.lines.isEmpty() -> listOf("(none)")
                else -> section.lines
            }
        }
        val sizes = bodies.map { body -> body.sumOf { utf8(it) + 1L } }
        val overhead = sections.sumOf { utf8("== ${it.name}") + 1L }
        val total = sizes.sum() + overhead
        val budgets = if (total <= maxBytes) sizes.toLongArray() else budgets(sizes, maxBytes.toLong() - overhead)
        val out = StringBuilder()
        sections.forEachIndexed { index, section ->
            out.append("== ").append(section.name).append('\n')
            val body = bodies[index]
            val kept = if (sizes[index] <= budgets[index]) body else cut(body, budgets[index], section.oldestFirst)
            for (line in kept) out.append(line).append('\n')
        }
        return out.toString()
    }

    /**
     * An equal share of [room] each, smallest section first: a section under its share keeps
     * everything and leaves the rest to the larger ones. A cut section keeps room for its cut line.
     */
    private fun budgets(sizes: List<Long>, room: Long): LongArray {
        val budgets = LongArray(sizes.size)
        var left = maxOf(0L, room)
        var count = sizes.size
        for (index in sizes.indices.sortedBy { sizes[it] }) {
            val share = left / count
            budgets[index] = if (sizes[index] <= share) sizes[index] else maxOf(0L, share - CUT_LINE_ROOM)
            left -= minOf(sizes[index], share)
            count--
        }
        return budgets
    }

    private fun cut(body: List<String>, budget: Long, oldestFirst: Boolean): List<String> {
        val ordered = if (oldestFirst) body.asReversed() else body
        val kept = ArrayList<String>()
        var used = 0L
        for (line in ordered) {
            val size = utf8(line) + 1L
            if (used + size > budget) break
            kept += line
            used += size
        }
        val dropped = body.size - kept.size
        if (dropped == 0) return body
        val marker = "(… $dropped older lines cut)"
        return if (oldestFirst) listOf(marker) + kept.asReversed() else kept + marker
    }

    private const val CUT_LINE_ROOM = 64L

    private fun utf8(text: String): Long = text.toByteArray(StandardCharsets.UTF_8).size.toLong()
}
