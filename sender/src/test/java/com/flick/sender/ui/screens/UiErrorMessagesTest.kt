package com.flick.sender.ui.screens

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.flick.sender.net.PairErrorKind
import com.flick.sender.net.SubtitleFetchOutcome
import com.flick.sender.net.SubtitleSearchOutcome
import com.flick.sender.selfupdate.SelfUpdatePhase
import com.flick.sender.selfupdate.SelfUpdateProblem
import com.flick.sender.update.TvUpdatePhase
import com.flick.sender.update.TvUpdateProblem
import com.flick.sender.update.UpdateRefusal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The ids `ui_error` records are the ones each screen shows, named by their resource entry. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UiErrorMessagesTest {

    private val resources = ApplicationProvider.getApplicationContext<Context>().resources
    private fun name(id: Int) = resources.getResourceEntryName(id)

    @Test fun everyCastErrorFaceNamesItsOwnTitle() {
        for (face in CastErrorFace.entries) {
            for (beforeStart in listOf(true, false)) for (sameSubnet in listOf(null, true, false)) {
                val entry = name(face.titleRes(beforeStart, sameSubnet))
                assertTrue("$face -> $entry", entry.startsWith("error_") && "_title" in entry)
            }
        }
        assertEquals("error_linkdropped_title_beforestart", name(CastErrorFace.LINK_DROPPED.titleRes(true, null)))
        assertEquals("error_noroute_title_unproven", name(CastErrorFace.ROUTER_BLOCKING.titleRes(true, null)))
    }

    @Test fun everyPairingOutcomeHasItsOwnMessage() {
        val names = PairErrorKind.entries.map { name(pairErrorMessage(it)) }
        assertTrue(names.all { it.startsWith("pair_error_") })
        assertEquals(names.size, names.toSet().size)
    }

    @Test fun onlyFailuresOfAnUpdateAreErrors() {
        assertNull(selfUpdateErrorMessage(SelfUpdatePhase.UpToDate))
        assertNull(selfUpdateErrorMessage(SelfUpdatePhase.Ready))
        assertEquals("self_update_signed_differently", name(selfUpdateErrorMessage(SelfUpdatePhase.SignedDifferently)!!))
        for (problem in SelfUpdateProblem.entries) {
            assertTrue(name(selfUpdateErrorMessage(SelfUpdatePhase.Failed(problem))!!).startsWith("self_update_failed_"))
        }
        assertNull(tvUpdateErrorMessage(TvUpdatePhase.Available, setupAvailable = false))
        assertNull(tvUpdateErrorMessage(TvUpdatePhase.Installing, setupAvailable = false))
        assertEquals("tv_update_too_old_setup", name(tvUpdateErrorMessage(TvUpdatePhase.TvTooOld, setupAvailable = true)!!))
        for (problem in TvUpdateProblem.entries) {
            assertTrue(name(tvUpdateErrorMessage(TvUpdatePhase.Failed(problem), false)!!).startsWith("tv_update_"))
        }
        for (reason in UpdateRefusal.entries) {
            assertTrue(name(tvUpdateErrorMessage(TvUpdatePhase.Refused(reason), false)!!).startsWith("tv_update_"))
        }
    }

    @Test fun subtitleFailuresMapToTheMessageTheSheetShows() {
        assertNull(subtitleSearchErrorMessage(SubtitleSearchOutcome.Found(emptyList())))
        assertNull(subtitleSearchErrorMessage(SubtitleSearchOutcome.NoKey))
        assertEquals("subs_error_offline", name(subtitleSearchErrorMessage(SubtitleSearchOutcome.Offline)!!))
        assertEquals("subs_error_unreadable", name(subtitleFetchErrorMessage(SubtitleFetchOutcome.Unreadable)!!))
        assertEquals("subs_too_large", name(subtitleFetchErrorMessage(SubtitleFetchOutcome.TooLarge)!!))
        assertNull(subtitleFetchErrorMessage(SubtitleFetchOutcome.NoKey))
    }
}
