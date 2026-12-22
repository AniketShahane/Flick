package com.flick.sender.logs

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TvLogRefreshTest {

    private val minute = 60_000L
    private val tv = "dHYtaWQtMDAwMDAwMDAwMA"

    private class Host(private val scope: TestScope) : TvLogRefresh.Host {
        var copiedAt: Long? = null
        var busy = false
        val fetches = mutableListOf<Pair<String, Long>>()
        var fetchTakesMs = 0L
        val finished = mutableListOf<String>()
        override fun tvBusy() = busy
        override suspend fun copiedAtMs(tvId: String) = copiedAt
        override suspend fun fetch(tvId: String) {
            fetches += tvId to scope.currentTime
            if (fetchTakesMs > 0) delay(fetchTakesMs)
            finished += tvId
        }
    }

    // Wall clock is the virtual clock plus a fixed epoch, so ages are exact.
    private fun TestScope.refresh(host: Host) = TvLogRefresh(this, { EPOCH + currentTime }, host)

    @Test
    fun dueFollowsTheContract() {
        val now = 100 * minute
        assertTrue(TvLogRefresh.due(null, now, 0))
        assertTrue(TvLogRefresh.due(now - 15 * minute, now, 0))
        assertFalse(TvLogRefresh.due(now - 15 * minute + 1, now, 0))
        // Older than 2 minutes and control dropped since: due.
        assertTrue(TvLogRefresh.due(now - 2 * minute, now, now - minute))
        assertFalse(TvLogRefresh.due(now - 2 * minute + 1, now, now - minute))
        // Older than 2 minutes but no drop since the copy: not due.
        assertFalse(TvLogRefresh.due(now - 10 * minute, now, now - 11 * minute))
    }

    @Test
    fun fetchesTwentySecondsAfterAuthenticationWithNoCopy() = runTest {
        val host = Host(this)
        val refresh = refresh(host)
        refresh.onControl(tv)
        advanceTimeBy(19_999); runCurrent()
        assertTrue(host.fetches.isEmpty())
        advanceTimeBy(1); runCurrent()
        assertEquals(listOf(tv to 20_000L), host.fetches)
    }

    @Test
    fun aDropBeforeTwentySecondsCancels() = runTest {
        val host = Host(this)
        val refresh = refresh(host)
        refresh.onControl(tv)
        advanceTimeBy(10_000); runCurrent()
        refresh.onControl(null)
        advanceTimeBy(60_000); runCurrent()
        assertTrue(host.fetches.isEmpty())
    }

    @Test
    fun aFreshCopyIsLeftAloneUnlessControlDroppedSinceIt() = runTest {
        val host = Host(this)
        val refresh = refresh(host)
        advanceTimeBy(30 * minute)
        host.copiedAt = EPOCH + currentTime
        // Authenticated, no drop since the copy: a 3-minute-old copy stays.
        refresh.onControl(tv)
        advanceTimeBy(3 * minute); runCurrent()
        assertTrue(host.fetches.isEmpty())
        // Dropped and back: now the copy is more than 2 minutes old and predates the drop.
        refresh.onControl(null)
        refresh.onControl(tv)
        advanceTimeBy(20_000); runCurrent()
        assertEquals(1, host.fetches.size)
    }

    @Test
    fun aCopyTakenAfterTheLastDropWaitsFifteenMinutes() = runTest {
        val host = Host(this)
        val refresh = refresh(host)
        refresh.onControl(tv)
        refresh.onControl(null)
        advanceTimeBy(minute)
        host.copiedAt = EPOCH + currentTime
        advanceTimeBy(5 * minute)
        refresh.onControl(tv)
        advanceTimeBy(20_000); runCurrent()
        // The only drop came before the copy, so only the 15-minute rule applies.
        assertTrue(host.fetches.isEmpty())
    }

    @Test
    fun aBusyTvDefersThreeTimesThenSkipsUntilTheNextAuthentication() = runTest {
        val host = Host(this)
        host.busy = true
        val refresh = refresh(host)
        refresh.onControl(tv)
        advanceTimeBy(30 * minute); runCurrent()
        assertTrue(host.fetches.isEmpty())
        // Still authenticated and now idle: nothing until control v2 authenticates again.
        host.busy = false
        advanceTimeBy(30 * minute); runCurrent()
        assertTrue(host.fetches.isEmpty())
        refresh.onControl(null)
        refresh.onControl(tv)
        advanceTimeBy(20_000); runCurrent()
        assertEquals(1, host.fetches.size)
    }

    @Test
    fun aTvFreeByTheLastDeferralIsFetched() = runTest {
        val host = Host(this)
        host.busy = true
        val refresh = refresh(host)
        refresh.onControl(tv)
        advanceTimeBy(79_000)
        host.busy = false
        advanceTimeBy(1_000); runCurrent()
        assertEquals(listOf(tv to 80_000L), host.fetches)
    }

    @Test
    fun aTvThatFreesUpLetsTheFetchGo() = runTest {
        val host = Host(this)
        host.busy = true
        val refresh = refresh(host)
        refresh.onControl(tv)
        advanceTimeBy(25_000)
        host.busy = false
        advanceTimeBy(15_000); runCurrent()
        assertEquals(listOf(tv to 40_000L), host.fetches)
    }

    @Test
    fun oneFetchPerAuthenticationAndNoRetry() = runTest {
        val host = Host(this)
        val refresh = refresh(host)
        refresh.onControl(tv)
        refresh.onControl(tv)
        advanceTimeBy(10 * minute); runCurrent()
        assertEquals(1, host.fetches.size)
    }

    @Test
    fun aCastStartingDropsAFetchInFlight() = runTest {
        val host = Host(this)
        host.fetchTakesMs = 5_000
        val refresh = refresh(host)
        refresh.onControl(tv)
        advanceTimeBy(21_000); runCurrent()
        assertEquals(1, host.fetches.size)
        refresh.onCastStarting()
        advanceTimeBy(10 * minute); runCurrent()
        assertTrue(host.finished.isEmpty())
        // Not retried until the next authentication.
        assertEquals(1, host.fetches.size)
    }

    @Test
    fun aCastStartingLeavesAWaitingRefreshToTheBusyCheck() = runTest {
        val host = Host(this)
        val refresh = refresh(host)
        refresh.onControl(tv)
        advanceTimeBy(10_000); runCurrent()
        refresh.onCastStarting()
        advanceTimeBy(10_000); runCurrent()
        assertEquals(listOf(tv), host.finished)
    }

    private companion object {
        const val EPOCH = 1_765_000_000_000L
    }
}
