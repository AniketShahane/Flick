package com.flick.sender.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The control client's build-on-first-dial holder. */
class BuiltOnFirstUseTest {

    @Test fun nothingIsBuiltUntilFirstUse() {
        val builds = AtomicInteger()
        val holder = BuiltOnFirstUse(build = { builds.incrementAndGet(); Any() }, dispose = {})

        assertFalse(holder.built)
        assertEquals(0, builds.get())

        val first = holder.get()
        assertTrue(holder.built)
        assertSame(first, holder.get())
        assertEquals(1, builds.get())
    }

    @Test fun closingBeforeAnyUseNeverBuildsJustToClose() {
        val builds = AtomicInteger()
        val disposed = AtomicInteger()
        val holder = BuiltOnFirstUse(build = { builds.incrementAndGet(); Any() }, dispose = { disposed.incrementAndGet() })

        holder.close()
        holder.close()

        assertEquals(0, builds.get())
        assertEquals(0, disposed.get())
    }

    @Test fun closingDisposesTheBuiltResourceOnceAndLaterUseFails() {
        val disposed = mutableListOf<Any>()
        val holder = BuiltOnFirstUse(build = { Any() }, dispose = { disposed += it })
        val built = holder.get()

        holder.close()
        holder.close()

        assertEquals(listOf(built), disposed)
        assertFalse(holder.built)
        try {
            holder.get()
            fail("a use after close must not build a client nobody will close")
        } catch (expected: IllegalStateException) {
        }
    }

    @Test fun concurrentFirstUsesBuildOnce() {
        val builds = AtomicInteger()
        val holder = BuiltOnFirstUse(
            build = { builds.incrementAndGet(); Thread.sleep(20); Any() },
            dispose = {},
        )
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        val results = (1..8).map { pool.submit<Any> { start.await(); holder.get() } }
        start.countDown()
        val seen = results.map { it.get(5, TimeUnit.SECONDS) }.toSet()
        pool.shutdown()

        assertEquals(1, builds.get())
        assertEquals(1, seen.size)
    }

    /** The app-start cost this exists to avoid: no eager Ktor client in ControlClient. */
    @Test fun theControlClientDoesNotBuildItsHttpClientEagerly() {
        val source = generateSequence(File("").absoluteFile) { it.parentFile }
            .flatMap { sequenceOf(File(it, CONTROL), File(it, "sender/$CONTROL")) }
            .firstOrNull { it.isFile }
            ?: throw AssertionError("cannot locate $CONTROL")
        val text = source.readText()

        assertFalse("ControlClient builds its HttpClient at construction", Regex("""val client\s*=\s*HttpClient\(""").containsMatchIn(text))
        assertTrue(text.contains("BuiltOnFirstUse("))
    }

    private companion object {
        const val CONTROL = "src/main/java/com/flick/sender/net/ControlClient.kt"
    }
}
