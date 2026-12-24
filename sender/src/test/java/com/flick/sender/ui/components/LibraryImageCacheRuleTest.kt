package com.flick.sender.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The library's decoded stills and art live in one app-wide Coil memory cache, and the film
 * stills are held nowhere else. Only Coil's own memory trims may shrink it: an app call that
 * empties it makes every tile decode and fade in again, which is how the library lost its
 * caching on 2026-12-08 (an on-hide `memoryCache.clear()`). This reads the phone's sources so no
 * such call can come back unnoticed.
 */
class LibraryImageCacheRuleTest {
    @Test
    fun noPhoneCodeEmptiesTheImageMemoryCache() {
        val sources = File("src/main/java")
        assertTrue("run from the :sender module directory, found ${sources.absolutePath}", sources.isDirectory)
        val offenders = sources.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file ->
                file.readLines().mapIndexedNotNull { line, text ->
                    "${file.relativeTo(sources)}:${line + 1}: ${text.trim()}".takeIf { CacheEmptying.containsMatchIn(text) }
                }
            }
            .toList()
        assertEquals("calls that empty the image memory cache", emptyList<String>(), offenders)
    }

    @Test
    fun theRuleSeesTheCallsItForbids() {
        listOf(
            "imageLoader.memoryCache?.clear()",
            "loader.memoryCache!!.clear()",
            "videoImageLoader(context).memoryCache?.trimMemory(level)",
            "memoryCache.remove(key)",
        ).forEach { assertTrue(it, CacheEmptying.containsMatchIn(it)) }
        assertTrue(!CacheEmptying.containsMatchIn("imageLoader.memoryCache?.get(MemoryCache.Key(thumbnailKey))"))
    }

    private companion object {
        val CacheEmptying = Regex("""memoryCache\s*(\?|!!)?\s*\.\s*(clear|trimMemory|remove)\s*\(""")
    }
}
