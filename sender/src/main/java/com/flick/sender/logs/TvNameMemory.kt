package com.flick.sender.logs

import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets

/**
 * Every TV name this phone has seen in the last [keepMs], so logs from before a TV was
 * renamed or forgotten are still masked. Private storage only: never in a bundle or a batch.
 * `<lastSeenMs>\t<name>` per line.
 */
internal class TvNameMemory(
    private val file: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val keepMs: Long = KEEP_MS,
) {
    private var names: MutableMap<String, Long>? = null

    /** Records [current] as seen now and returns every name kept, [current] included. Blocking. */
    @Synchronized
    fun remember(current: Collection<String>): Set<String> {
        val now = clock()
        val known = names ?: load().also { names = it }
        var changed = false
        for (name in current) {
            if (name.isEmpty() || name.any { it == '\n' || it == '\r' }) continue
            val seen = known[name]
            if (seen == null || now - seen >= REWRITE_AFTER_MS || seen > now) {
                known[name] = now
                changed = true
            }
        }
        if (known.values.removeAll { now - it > keepMs }) changed = true
        if (changed) save(known)
        return known.keys.toSet()
    }

    private fun load(): MutableMap<String, Long> {
        val out = LinkedHashMap<String, Long>()
        runCatching {
            if (!file.isFile) return out
            for (line in file.readLines(StandardCharsets.UTF_8)) {
                val tab = line.indexOf('\t')
                if (tab <= 0) continue
                val at = line.substring(0, tab).toLongOrNull() ?: continue
                out[line.substring(tab + 1)] = at
            }
        }
        return out
    }

    private fun save(known: Map<String, Long>) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            FileOutputStream(tmp).use { out ->
                out.write(known.entries.joinToString("") { "${it.value}\t${it.key}\n" }.toByteArray(StandardCharsets.UTF_8))
            }
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        }
    }

    companion object {
        const val FILE = "tv-names.txt"
        const val KEEP_MS = 30L * 24 * 60 * 60 * 1000
        private const val REWRITE_AFTER_MS = 24L * 60 * 60 * 1000
    }
}
