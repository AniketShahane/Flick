package com.flick.sender.net

import com.flick.sender.media.MovieHash
import com.flick.sender.media.VideoNames
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvSubtitleBrokerTest {

    private class FakePort : TvSubtitlePort<String> {
        var cast: TvSubtitleCast? = CAST_A
        val fingerprints = mutableListOf<String>()
        val queries = mutableListOf<TvSubtitleQuery>()
        val downloads = mutableListOf<Long>()
        val attached = mutableListOf<Pair<TvSubtitleCast, String>>()
        var releases = 0
        var attachAnswer = true
        var searchAnswer: suspend (TvSubtitleQuery) -> SubtitleSearchOutcome =
            { SubtitleSearchOutcome.Found(listOf(result(1))) }
        var downloadAnswer: suspend (OnlineSubtitle) -> TvSubtitleDownload<String> =
            { TvSubtitleDownload.Ready("file-${it.fileId}", "en", 17) }

        var castGate: CompletableDeferred<Unit>? = null
        var onCurrentCast: () -> Unit = {}

        override suspend fun currentCast(): TvSubtitleCast? {
            castGate?.await()
            onCurrentCast()
            return cast
        }
        override suspend fun fingerprint(cast: TvSubtitleCast): MovieHash.Fingerprint {
            fingerprints += cast.castId
            return MovieHash.Fingerprint("0123456789abcdef", cast.sizeBytes)
        }
        override suspend fun search(query: TvSubtitleQuery): SubtitleSearchOutcome {
            queries += query
            return searchAnswer(query)
        }
        override suspend fun download(subtitle: OnlineSubtitle): TvSubtitleDownload<String> {
            downloads += subtitle.fileId
            return downloadAnswer(subtitle)
        }
        override suspend fun attach(cast: TvSubtitleCast, file: String): Boolean {
            attached += cast to file
            return attachAnswer
        }
        override fun languages() = OpenSubtitlesLanguage.entries.map {
            TvSubtitleLanguage(it.code, if (it == OpenSubtitlesLanguage.ENGLISH) "English" else it.name)
        }
        override fun release() {
            releases++
        }
    }

    private val port = FakePort()
    private val logs = mutableListOf<String>()

    private fun TestScope.broker() =
        TvSubtitleBroker(port, clockMs = { testScheduler.currentTime }, log = { logs += it })

    private fun status(body: String) = JSONObject(body).getString("status")

    @Test fun searchAsksWhatThePhoneSheetPrefillsAndHashesTheFileOncePerCast() = runTest {
        val broker = broker()
        val body = JSONObject(broker.search(TOKEN_A, KEY_A, "en-GB"))
        broker.search(TOKEN_A, KEY_A, "fr")

        assertEquals("ok", body.getString("status"))
        assertEquals("en", body.getString("lang"))
        assertEquals(OpenSubtitlesLanguage.entries.size, body.getJSONArray("languages").length())
        assertEquals("1", body.getJSONArray("results").getJSONObject(0).getString("id"))
        val parsed = VideoNames.parse(CAST_A.name)
        val first = port.queries.first()
        assertEquals(parsed.searchQuery, first.query)
        assertEquals(parsed.year, first.year)
        assertEquals(parsed.season, first.season)
        assertEquals(parsed.episode, first.episode)
        assertEquals(MovieHash.Fingerprint("0123456789abcdef", CAST_A.sizeBytes), first.fingerprint)
        assertEquals(OpenSubtitlesLanguage.ENGLISH, first.language)
        assertEquals(OpenSubtitlesLanguage.FRENCH, port.queries[1].language)
        assertEquals(listOf("a"), port.fingerprints)
        assertEquals(OpenSubtitlesSearchPolicy.textQuery(parsed.searchQuery).value, body.getString("query"))
    }

    @Test fun anExactHashMatchMeansTheTitleWasNeverSearched() = runTest {
        port.searchAnswer = { SubtitleSearchOutcome.Found(listOf(result(1).copy(hashMatch = true))) }
        assertFalse(JSONObject(broker().search(TOKEN_A, KEY_A, null)).has("query"))
    }

    @Test fun aFetchFromThisCastsResultsAttachesExactlyOnce() = runTest {
        val broker = broker()
        broker.search(TOKEN_A, KEY_A, null)
        val body = JSONObject(broker.fetch(TOKEN_A, KEY_A, "1"))

        TvSubtitleWireTest.assertSameJson(
            JSONObject("""{"v":1,"status":"attached","label":"English","left":17}"""),
            body,
        )
        assertEquals(listOf(1L), port.downloads)
        assertEquals(listOf(CAST_A to "file-1"), port.attached)
    }

    @Test fun aLanguageThePhoneDoesNotNameAndNoQuotaAreLeftOut() = runTest {
        port.downloadAnswer = { TvSubtitleDownload.Ready("f", "xx", null) }
        val broker = broker()
        broker.search(TOKEN_A, KEY_A, null)
        TvSubtitleWireTest.assertSameJson(
            JSONObject("""{"v":1,"status":"attached"}"""),
            JSONObject(broker.fetch(TOKEN_A, KEY_A, "1")),
        )
    }

    @Test fun anIdThePhoneNeverFoundIsNeverDownloaded() = runTest {
        val broker = broker()
        assertEquals("unknown_id", status(broker.fetch(TOKEN_A, KEY_A, "1")))
        broker.search(TOKEN_A, KEY_A, null)
        assertEquals("unknown_id", status(broker.fetch(TOKEN_A, KEY_A, "2")))
        assertEquals("unknown_id", status(broker.fetch(TOKEN_A, KEY_A, "x1")))
        assertEquals("unknown_id", status(broker.fetch(TOKEN_A, KEY_A, null)))
        assertTrue(port.downloads.isEmpty())
        assertTrue(port.attached.isEmpty())
    }

    @Test fun onlyTheLastFourSearchesAreRemembered() = runTest {
        val broker = broker()
        for (id in 1L..5L) {
            port.searchAnswer = { SubtitleSearchOutcome.Found(listOf(result(id))) }
            broker.search(TOKEN_A, KEY_A, null)
        }
        assertEquals("unknown_id", status(broker.fetch(TOKEN_A, KEY_A, "1")))
        assertEquals("attached", status(broker.fetch(TOKEN_A, KEY_A, "2")))
        assertEquals("attached", status(broker.fetch(TOKEN_A, KEY_A, "5")))
    }

    @Test fun aNewCastForgetsTheOldOnesResultsAndHash() = runTest {
        val broker = broker()
        broker.search(TOKEN_A, KEY_A, null)
        port.cast = CAST_B
        assertEquals("unknown_id", status(broker.fetch(TOKEN_B, KEY_B, "1")))
        broker.search(TOKEN_B, KEY_B, null)
        assertEquals(listOf("a", "b"), port.fingerprints)
        assertTrue(port.downloads.isEmpty())
    }

    @Test fun anEndedCastLosesItsResultsAndClosesTheClient() = runTest {
        val broker = broker()
        broker.search(TOKEN_A, KEY_A, null)
        broker.onCastEnded("a")
        assertEquals(1, port.releases)
        assertEquals("unknown_id", status(broker.fetch(TOKEN_A, KEY_A, "1")))
        broker.search(TOKEN_A, KEY_A, null)
        assertEquals(listOf("a", "a"), port.fingerprints)
    }

    @Test fun aTokenOrFileThatIsNotTheCurrentCastsIsStale() = runTest {
        val broker = broker()
        broker.search(TOKEN_A, KEY_A, null)
        assertEquals("stale", status(broker.search(TOKEN_B, KEY_A, null)))
        assertEquals("stale", status(broker.search(TOKEN_A, KEY_B, null)))
        assertEquals("stale", status(broker.fetch(TOKEN_B, KEY_A, "1")))
        port.cast = null
        assertEquals("stale", status(broker.search(TOKEN_A, KEY_A, null)))
        assertEquals("stale", status(broker.fetch(TOKEN_A, KEY_A, "1")))
        assertTrue(port.downloads.isEmpty())
    }

    @Test fun aCastThatEndsDuringTheSearchIsStale() = runTest {
        port.searchAnswer = {
            port.cast = CAST_B
            SubtitleSearchOutcome.Found(listOf(result(1)))
        }
        assertEquals("stale", status(broker().search(TOKEN_A, KEY_A, null)))
    }

    @Test fun aCastThatMovedOnBeforeTheAdoptionIsStale() = runTest {
        port.attachAnswer = false
        val broker = broker()
        broker.search(TOKEN_A, KEY_A, null)
        assertEquals("stale", status(broker.fetch(TOKEN_A, KEY_A, "1")))
        assertEquals(1, port.attached.size)
    }

    @Test fun everySearchFailureIsItsContractStatusAndNothingElse() = runTest {
        val broker = broker()
        val arms = mapOf(
            SubtitleSearchOutcome.NoKey to "no_key",
            SubtitleSearchOutcome.Offline to "offline",
            SubtitleSearchOutcome.BadKey to "bad_key",
            SubtitleSearchOutcome.RateLimited to "rate",
            SubtitleSearchOutcome.Unavailable to "unavailable",
        )
        arms.forEach { (outcome, wire) ->
            port.searchAnswer = { outcome }
            TvSubtitleWireTest.assertSameJson(
                JSONObject().put("v", 1).put("status", wire),
                JSONObject(broker.search(TOKEN_A, KEY_A, null)),
            )
        }
    }

    @Test fun everyDownloadFailureIsPassedOnAndAttachesNothing() = runTest {
        val broker = broker()
        broker.search(TOKEN_A, KEY_A, null)
        val failures = TvSubtitleStatus.entries - setOf(
            TvSubtitleStatus.OK, TvSubtitleStatus.ATTACHED,
        )
        failures.forEach { failure ->
            port.downloadAnswer = { TvSubtitleDownload.Failed(failure) }
            assertEquals(failure.wire, status(broker.fetch(TOKEN_A, KEY_A, "1")))
        }
        assertTrue(port.attached.isEmpty())
    }

    @Test fun oneDownloadAtATime() = runTest {
        val gate = CompletableDeferred<Unit>()
        port.downloadAnswer = {
            gate.await()
            TvSubtitleDownload.Ready("f", "en", null)
        }
        val broker = broker()
        broker.search(TOKEN_A, KEY_A, null)
        val first = async { broker.fetch(TOKEN_A, KEY_A, "1") }
        runCurrent()
        assertEquals("busy", status(broker.fetch(TOKEN_A, KEY_A, "1")))
        gate.complete(Unit)
        assertEquals("attached", status(first.await()))
        assertEquals("attached", status(broker.fetch(TOKEN_A, KEY_A, "1")))
        assertEquals(2, port.attached.size)
    }

    /** The TV hangs up on a search a newer one replaces; the phone stops it and forgets it. */
    @Test fun theNewestSearchForACastWins() = runTest {
        val gates = mutableListOf<CompletableDeferred<Unit>>()
        port.searchAnswer = {
            val gate = CompletableDeferred<Unit>().also { gates += it }
            gate.await()
            SubtitleSearchOutcome.Found(listOf(result(gates.size.toLong())))
        }
        val broker = broker()
        val first = async { broker.search(TOKEN_A, KEY_A, null) }
        runCurrent()
        val second = async { broker.search(TOKEN_A, KEY_A, null) }
        runCurrent()
        assertTrue(first.isCompleted)
        assertEquals("unavailable", status(first.await()))
        port.searchAnswer = { SubtitleSearchOutcome.Found(listOf(result(3))) }
        // Two slow searches went out; the third still gets a slot.
        assertEquals("ok", status(broker.search(TOKEN_A, KEY_A, null)))
        assertEquals("unavailable", status(second.await()))
        assertEquals(3, port.queries.size)
        // Even released late, a superseded search's results are never remembered.
        gates.forEach { it.complete(Unit) }
        runCurrent()
        assertEquals("unknown_id", status(broker.fetch(TOKEN_A, KEY_A, "1")))
        assertEquals("unknown_id", status(broker.fetch(TOKEN_A, KEY_A, "2")))
        assertEquals("attached", status(broker.fetch(TOKEN_A, KEY_A, "3")))
        assertEquals(listOf(3L), port.downloads)
    }

    /** Superseded after its list came back but before it was kept: the list is still dropped. */
    @Test fun aSupersededSearchsLateResultsAreNotRemembered() = runTest {
        val broker = broker()
        var reads = 0
        var second: String? = null
        port.onCurrentCast = {
            // The second read is the first search's recheck after its list came back.
            if (++reads == 2) {
                port.searchAnswer = { SubtitleSearchOutcome.Found(listOf(result(2))) }
                launch(start = CoroutineStart.UNDISPATCHED) { second = broker.search(TOKEN_A, KEY_A, null) }
            }
        }
        assertEquals("unavailable", status(broker.search(TOKEN_A, KEY_A, null)))
        runCurrent()
        assertEquals("ok", status(second!!))
        assertEquals("unknown_id", status(broker.fetch(TOKEN_A, KEY_A, "1")))
        assertEquals("attached", status(broker.fetch(TOKEN_A, KEY_A, "2")))
    }

    @Test fun atMostTwoSearchesAtOnce() = runTest {
        val gate = CompletableDeferred<Unit>()
        port.castGate = gate
        val broker = broker()
        val first = async { broker.search(TOKEN_A, KEY_A, null) }
        val second = async { broker.search(TOKEN_B, KEY_B, null) }
        runCurrent()
        assertEquals("busy", status(broker.search("token-c", KEY_A, null)))
        gate.complete(Unit)
        assertEquals("ok", status(first.await()))
        assertEquals("stale", status(second.await()))
        assertEquals("ok", status(broker.search(TOKEN_A, KEY_A, null)))
        assertEquals(2, port.queries.size)
    }

    @Test fun eachHandlerIsBoundedAtFortySeconds() = runTest {
        port.searchAnswer = { awaitCancellation() }
        val broker = broker()
        assertEquals("unavailable", status(broker.search(TOKEN_A, KEY_A, null)))
        assertEquals(40_000L, testScheduler.currentTime)

        port.searchAnswer = { SubtitleSearchOutcome.Found(listOf(result(1))) }
        broker.search(TOKEN_A, KEY_A, null)
        port.downloadAnswer = { awaitCancellation() }
        assertEquals("unavailable", status(broker.fetch(TOKEN_A, KEY_A, "1")))
        assertEquals(80_000L, testScheduler.currentTime)
        // The bound released the single flight.
        port.downloadAnswer = { TvSubtitleDownload.Ready("f", "en", null) }
        assertEquals("attached", status(broker.fetch(TOKEN_A, KEY_A, "1")))
    }

    @Test fun logsCarryOnlyStatusLanguageCountAndTime() = runTest {
        val broker = broker()
        broker.search(TOKEN_A, KEY_A, "de")
        broker.fetch(TOKEN_A, KEY_A, "1")
        broker.search(TOKEN_B, KEY_A, null)
        assertEquals(
            listOf(
                "tvsubs search status=ok lang=de results=1 ms=0",
                "tvsubs fetch status=attached ms=0",
                "tvsubs search status=stale lang=en results=0 ms=0",
            ),
            logs,
        )
    }

    private companion object {
        const val TOKEN_A = "token-a"
        const val TOKEN_B = "token-b"
        const val KEY_A = "content://media/external/video/media/1"
        const val KEY_B = "content://media/external/video/media/2"
        val CAST_A = TvSubtitleCast("a", TOKEN_A, KEY_A, "Dune.Part.Two.2024.2160p.WEB-DL.mkv", 9_000_000_000L)
        val CAST_B = TvSubtitleCast("b", TOKEN_B, KEY_B, "Severance - S02E01.mkv", 2_000_000_000L)

        fun result(id: Long) =
            OnlineSubtitle(fileId = id, fileName = "file$id.srt", language = "en", release = "", downloads = 3)
    }
}
