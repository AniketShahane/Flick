package com.flick.sender.net

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SubtitleLoadsTest {

    @Test fun formatsComeFromTheExtensionOnly() {
        assertEquals("srt", SubtitleLoads.formatOf("Some.Film.2020.en.SRT"))
        assertEquals("vtt", SubtitleLoads.formatOf("vtt"))
        assertEquals("ass", SubtitleLoads.formatOf("a.b.ass"))
        assertEquals("unknown", SubtitleLoads.formatOf("film.sub"))
        assertEquals("unknown", SubtitleLoads.formatOf(null))
        assertEquals("unknown", SubtitleLoads.formatOf("noextension"))
    }

    @Test fun languageCodesBecomeTokens() {
        assertEquals("en", SubtitleLoads.languageToken("en"))
        assertEquals("pt_br", SubtitleLoads.languageToken("pt-BR"))
        assertEquals("unknown", SubtitleLoads.languageToken("English subtitles"))
        assertEquals("unknown", SubtitleLoads.languageToken(null))
    }

    @Test fun theSourceIsReadFromTheUri() {
        val cache = "/data/user/0/com.flick.sender/cache"
        assertEquals("sidecar", SubtitleLoads.sourceOf(Uri.parse("content://docs/document/1"), cache))
        assertEquals("opensubtitles", SubtitleLoads.sourceOf(Uri.fromFile(java.io.File("$cache/subtitles/a.srt")), cache))
        assertEquals("remembered", SubtitleLoads.sourceOf(Uri.fromFile(java.io.File("/data/user/0/com.flick.sender/files/s/a.srt")), cache))
    }

    @Test fun everyOutcomeHasASpelledOutCause() {
        val search = listOf(
            SubtitleSearchOutcome.Found(emptyList()), SubtitleSearchOutcome.NoKey, SubtitleSearchOutcome.Offline,
            SubtitleSearchOutcome.BadKey, SubtitleSearchOutcome.RateLimited, SubtitleSearchOutcome.Unavailable,
        ).map(SubtitleLoads::causeOf)
        assertEquals(listOf("none", "no_key", "offline", "bad_key", "rate_limited", "unavailable"), search)
        val fetch = listOf(
            SubtitleFetchOutcome.NoKey, SubtitleFetchOutcome.Offline, SubtitleFetchOutcome.BadKey,
            SubtitleFetchOutcome.RateLimited, SubtitleFetchOutcome.QuotaSpent, SubtitleFetchOutcome.LinkRejected,
            SubtitleFetchOutcome.TooLarge, SubtitleFetchOutcome.NotSaved, SubtitleFetchOutcome.Unreadable,
            SubtitleFetchOutcome.Unavailable,
        ).map(SubtitleLoads::causeOf)
        assertEquals(
            listOf(
                "no_key", "offline", "bad_key", "rate_limited", "quota_spent", "link_rejected", "too_large",
                "not_saved", "unreadable", "unavailable",
            ),
            fetch,
        )
    }

    @Test fun aSendSaysWhatHappenedToIt() {
        assertEquals("ok" to "none", SubtitleLoads.sendOutcome(carried = true, served = true, owed = false, notConnected = false))
        assertEquals("owed" to "none", SubtitleLoads.sendOutcome(carried = true, served = true, owed = true, notConnected = false))
        assertEquals("fail" to "not_connected", SubtitleLoads.sendOutcome(true, true, owed = false, notConnected = true))
        assertEquals("fail" to "origin", SubtitleLoads.sendOutcome(carried = false, served = true, owed = false, notConnected = false))
        assertEquals("fail" to "not_served", SubtitleLoads.sendOutcome(carried = false, served = false, owed = true, notConnected = false))
    }
}
