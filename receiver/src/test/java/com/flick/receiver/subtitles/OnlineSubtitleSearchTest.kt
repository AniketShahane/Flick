package com.flick.receiver.subtitles

import com.flick.receiver.net.OnlineSubtitleFailure
import com.flick.receiver.net.OnlineSubtitleLanguage
import com.flick.receiver.net.OnlineSubtitleResult
import com.flick.receiver.net.PhoneFetchReply
import com.flick.receiver.net.PhoneSearchReply
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OnlineSubtitleSearchTest {

    private class FakeSource : OnlineSubtitleSource {
        val searches = mutableListOf<Pair<String, String?>>()
        val fetches = mutableListOf<Pair<String, String>>()
        val pendingSearches = mutableListOf<CompletableDeferred<PhoneSearchReply>>()
        val pendingFetches = mutableListOf<CompletableDeferred<PhoneFetchReply>>()
        var cancelledSearches = 0

        override suspend fun search(mediaUrl: String, lang: String?): PhoneSearchReply {
            searches += mediaUrl to lang
            val reply = CompletableDeferred<PhoneSearchReply>().also { pendingSearches += it }
            try {
                return reply.await()
            } catch (e: kotlinx.coroutines.CancellationException) {
                cancelledSearches++
                throw e
            }
        }

        override suspend fun fetch(mediaUrl: String, id: String): PhoneFetchReply {
            fetches += mediaUrl to id
            return CompletableDeferred<PhoneFetchReply>().also { pendingFetches += it }.await()
        }
    }

    private class FakeStore(var value: String? = null) : SubtitleLanguageStore {
        override fun load() = value
        override fun save(code: String) { value = code }
    }

    private val languages = listOf(OnlineSubtitleLanguage("en", "English"), OnlineSubtitleLanguage("fr", "French"))
    private fun result(id: String) = OnlineSubtitleResult(id, "$id.srt", "en", false, false, false, false, false, null, null, null, null, null)
    private fun ok(lang: String, vararg ids: String) = PhoneSearchReply.Ok(lang, null, languages, ids.map(::result))

    private val urlA = "http://192.168.1.20:8080/v/AAAAAAAAAAAAAAAAAAAAAA"
    private var cast: OnlineSubtitleCast? = OnlineSubtitleCast("cast-a", urlA)

    private val journal = mutableListOf<Map<String, String>>()

    private fun TestScope.holder(source: FakeSource, store: FakeStore = FakeStore(), system: String = "en-US") =
        OnlineSubtitleSearch(
            scope = backgroundScope,
            source = source,
            store = store,
            currentCast = { cast },
            systemLanguage = { system },
            journal = { fields -> journal += fields.associate { (k, v) -> k to v.toString() } },
        )

    @Test
    fun everySearchAndDownloadIsJournaledWithItsResult() = runTest(UnconfinedTestDispatcher()) {
        val source = FakeSource()
        val search = holder(source)
        search.open()
        source.pendingSearches.single().complete(ok("en", "1", "2"))
        runCurrent()
        search.pick("1")
        source.pendingFetches.single().complete(PhoneFetchReply.Attached("Film.en.srt", null))
        runCurrent()
        search.retry()
        source.pendingSearches[1].complete(ok("en"))
        runCurrent()
        search.retry()
        source.pendingSearches[2].complete(PhoneSearchReply.Failed(OnlineSubtitleFailure.Offline))
        runCurrent()

        assertEquals(
            listOf(
                mapOf("source" to "opensubtitles", "step" to "search", "format" to "unknown", "result" to "ok", "cause" to "none", "results" to "2"),
                mapOf("source" to "opensubtitles", "step" to "download", "format" to "srt", "result" to "ok", "cause" to "none"),
                mapOf("source" to "opensubtitles", "step" to "search", "format" to "unknown", "result" to "none", "cause" to "none", "results" to "0"),
                mapOf("source" to "opensubtitles", "step" to "search", "format" to "unknown", "result" to "fail", "cause" to "Offline"),
            ),
            journal,
        )
    }

    @Test
    fun firstUseSearchesInTheSystemLanguageAndCachesTheResults() = runTest(UnconfinedTestDispatcher()) {
        val source = FakeSource()
        val search = holder(source)
        assertEquals("en-US", search.state.value.language)
        search.open()
        assertEquals(OnlineSubtitlePhase.Searching, search.state.value.phase)
        assertEquals(listOf(urlA to "en-US"), source.searches)
        source.pendingSearches.single().complete(ok("en", "1", "2"))
        runCurrent()
        val state = search.state.value
        assertEquals(OnlineSubtitlePhase.Results, state.phase)
        assertEquals(listOf("1", "2"), state.results.map { it.id })
        assertEquals("English", state.languageName)

        search.open()
        assertEquals(1, source.searches.size)
        assertEquals(OnlineSubtitlePhase.Results, search.state.value.phase)
    }

    @Test
    fun aRememberedLanguageWinsOverTheSystemOne() = runTest(UnconfinedTestDispatcher()) {
        val search = holder(FakeSource(), FakeStore("fr"))
        assertEquals("fr", search.state.value.language)
        assertEquals("en", holder(FakeSource(), FakeStore("bad tag"), system = "").state.value.language)
    }

    @Test
    fun choosingALanguageRemembersItCancelsTheOldSearchAndCachesPerLanguage() = runTest(UnconfinedTestDispatcher()) {
        val source = FakeSource()
        val store = FakeStore()
        val search = holder(source, store)
        search.open()
        search.chooseLanguage("fr")
        assertEquals("fr", store.value)
        assertEquals(1, source.cancelledSearches)
        assertEquals(listOf(urlA to "en-US", urlA to "fr"), source.searches)
        // The cancelled search's late answer is never shown.
        source.pendingSearches[0].complete(ok("en", "9"))
        source.pendingSearches[1].complete(ok("fr", "3"))
        runCurrent()
        assertEquals(listOf("3"), search.state.value.results.map { it.id })

        search.chooseLanguage("en")
        source.pendingSearches[2].complete(ok("en", "1"))
        runCurrent()
        assertEquals(listOf("1"), search.state.value.results.map { it.id })

        search.chooseLanguage("fr")
        assertEquals(3, source.searches.size)
        assertEquals(listOf("3"), search.state.value.results.map { it.id })
        assertEquals(OnlineSubtitlePhase.Results, search.state.value.phase)

        search.chooseLanguage("not a tag")
        assertEquals("fr", store.value)
    }

    @Test
    fun aFailedSearchOffersRetryWhichAsksAgain() = runTest(UnconfinedTestDispatcher()) {
        val source = FakeSource()
        val search = holder(source)
        search.open()
        source.pendingSearches[0].complete(PhoneSearchReply.Failed(OnlineSubtitleFailure.Unreachable))
        runCurrent()
        assertEquals(OnlineSubtitlePhase.Failed(OnlineSubtitleFailure.Unreachable, duringFetch = false), search.state.value.phase)
        search.retry()
        assertEquals(2, source.searches.size)
        assertEquals(OnlineSubtitlePhase.Searching, search.state.value.phase)
    }

    @Test
    fun oneFetchAtATimeAndAFailedFetchKeepsTheResults() = runTest(UnconfinedTestDispatcher()) {
        val source = FakeSource()
        val search = holder(source)
        search.open()
        source.pendingSearches[0].complete(ok("en", "1", "2"))
        runCurrent()

        search.pick("1")
        assertEquals(OnlineSubtitlePhase.Downloading("1"), search.state.value.phase)
        search.pick("2")
        search.chooseLanguage("fr")
        search.retry()
        assertEquals(listOf(urlA to "1"), source.fetches)
        assertEquals(1, source.searches.size)

        source.pendingFetches[0].complete(PhoneFetchReply.Failed(OnlineSubtitleFailure.Quota))
        runCurrent()
        assertEquals(OnlineSubtitlePhase.Failed(OnlineSubtitleFailure.Quota, duringFetch = true), search.state.value.phase)
        assertEquals(listOf("1", "2"), search.state.value.results.map { it.id })

        search.pick("2")
        source.pendingFetches[1].complete(PhoneFetchReply.Attached("English", 4))
        runCurrent()
        assertEquals(OnlineSubtitlePhase.Attached("English"), search.state.value.phase)
        search.acknowledgeAttached()
        assertEquals(OnlineSubtitlePhase.Results, search.state.value.phase)
    }

    @Test
    fun anIdTheSearchNeverReturnedIsNotFetched() = runTest(UnconfinedTestDispatcher()) {
        val source = FakeSource()
        val search = holder(source)
        search.open()
        source.pendingSearches[0].complete(ok("en", "1"))
        runCurrent()
        search.pick("999")
        assertTrue(source.fetches.isEmpty())
    }

    @Test
    fun anUnknownIdSearchesAgain() = runTest(UnconfinedTestDispatcher()) {
        val source = FakeSource()
        val search = holder(source)
        search.open()
        source.pendingSearches[0].complete(ok("en", "1"))
        runCurrent()
        search.pick("1")
        source.pendingFetches[0].complete(PhoneFetchReply.Failed(OnlineSubtitleFailure.UnknownId))
        runCurrent()
        assertEquals(2, source.searches.size)
        assertEquals(OnlineSubtitlePhase.Searching, search.state.value.phase)
    }

    @Test
    fun aNewCastDropsEverythingTheOldOneHeld() = runTest(UnconfinedTestDispatcher()) {
        val source = FakeSource()
        val search = holder(source)
        search.open()
        source.pendingSearches[0].complete(ok("en", "1"))
        runCurrent()
        search.pick("1")

        val urlB = "http://192.168.1.20:8080/v/BBBBBBBBBBBBBBBBBBBBBB"
        cast = OnlineSubtitleCast("cast-b", urlB)
        search.onCastChanged("cast-b")
        assertEquals(OnlineSubtitlePhase.Idle, search.state.value.phase)
        assertTrue(search.state.value.results.isEmpty())
        // The old cast's late answer changes nothing.
        source.pendingFetches[0].complete(PhoneFetchReply.Attached(null, null))
        runCurrent()
        assertEquals(OnlineSubtitlePhase.Idle, search.state.value.phase)

        search.open()
        assertEquals(urlB to "en-US", source.searches.last())
        assertEquals(2, source.searches.size)
    }

    @Test
    fun aCastThatChangedUnderTheHolderIsNoticedOnTheNextRequest() = runTest(UnconfinedTestDispatcher()) {
        val source = FakeSource()
        val search = holder(source)
        search.open()
        source.pendingSearches[0].complete(ok("en", "1"))
        runCurrent()
        cast = OnlineSubtitleCast("cast-b", "http://192.168.1.20:8080/v/BBBBBBBBBBBBBBBBBBBBBB")
        search.open()
        assertEquals(2, source.searches.size)
    }

    @Test
    fun noCastMeansNoRequest() = runTest(UnconfinedTestDispatcher()) {
        val source = FakeSource()
        cast = null
        val search = holder(source)
        search.open()
        assertTrue(source.searches.isEmpty())
        assertEquals(OnlineSubtitlePhase.Failed(OnlineSubtitleFailure.Unavailable, duringFetch = false), search.state.value.phase)
    }
}
