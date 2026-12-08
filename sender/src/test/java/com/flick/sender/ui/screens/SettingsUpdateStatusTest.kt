package com.flick.sender.ui.screens

import com.flick.sender.R
import com.flick.sender.selfupdate.SelfUpdatePhase
import com.flick.sender.selfupdate.SelfUpdateProblem
import com.flick.sender.selfupdate.SelfUpdateState
import com.flick.sender.update.CarriedTvManifest
import com.flick.sender.update.TvBuildStatus
import com.flick.sender.update.TvUpdatePhase
import com.flick.sender.update.TvUpdateProblem
import com.flick.sender.update.TvUpdateState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The one status line each row of Settings > Updates shows. The rows replaced two sections
 * that printed the builds on lines of their own, so wherever a build is known the line must
 * still carry it, and every other phase must keep the message it had before.
 */
class SettingsUpdateStatusTest {

    private fun phone(phase: SelfUpdatePhase, latest: Long? = null, busy: Boolean = false) =
        SelfUpdateState(installed = 372L, latest = latest, phase = phase, busy = busy)

    @Test
    fun phoneLinesCarryTheBuildWhereItIsKnown() {
        assertEquals(StatusLine(R.string.self_update_not_checked, listOf(372)), phoneUpdateStatus(phone(SelfUpdatePhase.Idle)))
        assertEquals(StatusLine(R.string.update_up_to_date_build, listOf(372)), phoneUpdateStatus(phone(SelfUpdatePhase.UpToDate, latest = 372L)))
        assertEquals(
            StatusLine(R.string.self_update_available_build, listOf(373)),
            phoneUpdateStatus(phone(SelfUpdatePhase.Available, latest = 373L)),
        )
        assertEquals(
            StatusLine(R.string.self_update_ready_build, listOf(373)),
            phoneUpdateStatus(phone(SelfUpdatePhase.Ready, latest = 373L)),
        )
    }

    @Test
    fun phoneLinesFallBackToTheGenericMessageWithoutALatestBuild() {
        assertEquals(StatusLine(R.string.self_update_available), phoneUpdateStatus(phone(SelfUpdatePhase.Available)))
        assertEquals(StatusLine(R.string.self_update_ready), phoneUpdateStatus(phone(SelfUpdatePhase.Ready)))
    }

    @Test
    fun aReadyBuildHeldByACastSaysWhyItWaits() {
        assertEquals(
            StatusLine(R.string.self_update_busy),
            phoneUpdateStatus(phone(SelfUpdatePhase.Ready, latest = 373L, busy = true)),
        )
    }

    @Test
    fun otherPhoneLinesKeepTheirMessages() {
        assertEquals(StatusLine(R.string.self_update_downloading, listOf(45)), phoneUpdateStatus(phone(SelfUpdatePhase.Downloading(45))))
        assertEquals(StatusLine(R.string.self_update_checking), phoneUpdateStatus(phone(SelfUpdatePhase.Checking)))
        assertEquals(StatusLine(R.string.self_update_installing), phoneUpdateStatus(phone(SelfUpdatePhase.Installing)))
        assertEquals(StatusLine(R.string.self_update_confirm), phoneUpdateStatus(phone(SelfUpdatePhase.Confirm)))
        assertEquals(
            StatusLine(R.string.self_update_signed_differently),
            phoneUpdateStatus(phone(SelfUpdatePhase.SignedDifferently)),
        )
        assertEquals(
            StatusLine(R.string.self_update_failed_network),
            phoneUpdateStatus(phone(SelfUpdatePhase.Failed(SelfUpdateProblem.NETWORK))),
        )
    }

    private val carried = CarriedTvManifest(versionCode = 372, versionName = "1.0.372", size = 1L, sha256 = "0".repeat(64))
    private val tv371 = TvBuildStatus(versionCode = 371, versionName = "1.0.371", installAllowed = true, busy = false)

    private fun tv(phase: TvUpdatePhase, running: TvBuildStatus? = tv371, castBlocked: Boolean = false) =
        TvUpdateState(carried = carried, tv = running, phase = phase, castBlocked = castBlocked)

    @Test
    fun noCarriedBuildMeansNoTvLine() {
        assertNull(tvUpdateStatus(TvUpdateState(carried = null, tv = null, phase = TvUpdatePhase.Hidden), setupAvailable = true))
    }

    @Test
    fun tvLinesCarryBothBuildsWhereTheTvsIsKnown() {
        assertEquals(
            StatusLine(R.string.tv_update_ready_builds, listOf(372, 371)),
            tvUpdateStatus(tv(TvUpdatePhase.Available), setupAvailable = true),
        )
        assertEquals(
            StatusLine(R.string.update_up_to_date_build, listOf(372)),
            tvUpdateStatus(tv(TvUpdatePhase.UpToDate, running = tv371.copy(versionCode = 372)), setupAvailable = true),
        )
    }

    @Test
    fun tvLinesFallBackWithoutTheTvsBuild() {
        assertEquals(StatusLine(R.string.tv_update_available), tvUpdateStatus(tv(TvUpdatePhase.Available, running = null), setupAvailable = true))
        assertEquals(StatusLine(R.string.tv_update_up_to_date), tvUpdateStatus(tv(TvUpdatePhase.UpToDate, running = null), setupAvailable = true))
    }

    @Test
    fun aLiveCastStillExplainsWhyTheTvWaits() {
        assertEquals(
            StatusLine(R.string.tv_update_cast_blocked),
            tvUpdateStatus(tv(TvUpdatePhase.Available, castBlocked = true), setupAvailable = true),
        )
    }

    @Test
    fun otherTvLinesKeepTheirMessages() {
        assertEquals(StatusLine(R.string.tv_update_sending, listOf(50)), tvUpdateStatus(tv(TvUpdatePhase.Sending(50L, 100L)), true))
        assertEquals(StatusLine(R.string.tv_update_sending, listOf(0)), tvUpdateStatus(tv(TvUpdatePhase.Sending(5L, 0L)), true))
        assertEquals(StatusLine(R.string.tv_update_done, listOf(372)), tvUpdateStatus(tv(TvUpdatePhase.Done(tv371.copy(versionCode = 372))), true))
        assertEquals(StatusLine(R.string.tv_update_not_connected), tvUpdateStatus(tv(TvUpdatePhase.NotConnected, running = null), true))
        assertEquals(StatusLine(R.string.tv_update_too_old_setup), tvUpdateStatus(tv(TvUpdatePhase.TvTooOld), setupAvailable = true))
        assertEquals(StatusLine(R.string.tv_update_too_old), tvUpdateStatus(tv(TvUpdatePhase.TvTooOld), setupAvailable = false))
        assertEquals(StatusLine(R.string.tv_update_confirm), tvUpdateStatus(tv(TvUpdatePhase.ConfirmOnTv), true))
        assertEquals(
            StatusLine(R.string.tv_update_failed_lost),
            tvUpdateStatus(tv(TvUpdatePhase.Failed(TvUpdateProblem.LOST)), true),
        )
    }
}
