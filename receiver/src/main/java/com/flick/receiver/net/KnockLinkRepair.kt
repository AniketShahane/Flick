package com.flick.receiver.net

import android.content.Context
import android.net.wifi.WifiManager
import com.flick.receiver.util.IncidentJournal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.net.InetAddress

/**
 * The doorbell's half of the direct-link repair. A phone that accepts no connection on its
 * doorbell may be one this TV still holds a direct link to after the phone dropped its end.
 * [DirectLinkReset.watch] looks for that for ten minutes after a cast or a control session;
 * a link orphaned later, or one that outlived that watch, is met here first, as a knock
 * that goes nowhere.
 *
 * The rule is [DirectLinkReset]'s: only a phone that does not answer, and never while a
 * cast's media is moving or has just stopped, when both ends may still hold the link.
 */
internal object KnockLinkRepair {
    private const val PROBE_TIMEOUT_MS = 1_500

    /** [lastMediaByteAtMs] is `elapsedRealtime`, [Long.MIN_VALUE] before any. */
    fun allowed(castActive: Boolean, lastMediaByteAtMs: Long, nowMs: Long): Boolean =
        blocker(castActive, lastMediaByteAtMs, nowMs) == null

    /** Why a repair may not run now, journaled by name; null when it may. */
    fun blocker(castActive: Boolean, lastMediaByteAtMs: Long, nowMs: Long): String? = when {
        castActive -> "cast"
        lastMediaByteAtMs != Long.MIN_VALUE && nowMs - lastMediaByteAtMs < IdleLinkChecks.DELAYS_MS.first() -> "media_recent"
        else -> null
    }

    /** True when a teardown was asked for and the link has had a moment to clear. Every skip is journaled. */
    suspend fun run(context: Context, host: String, blocker: () -> String?): Boolean = withContext(Dispatchers.IO) {
        blocker()?.let { return@withContext skipped(it) }
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java) ?: return@withContext skipped("no_wifi")
        if (!runCatching { wifi.isTdlsSupported }.getOrDefault(false)) return@withContext skipped("unsupported")
        val address = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return@withContext skipped("no_address")
        if (DirectLinkReset.answers(address, PROBE_TIMEOUT_MS)) return@withContext skipped("probe_answered")
        // The probe blocks for up to its timeout: a round stopped, or a cast adopted, inside it is seen here.
        currentCoroutineContext().ensureActive()
        blocker()?.let { return@withContext skipped(it) }
        DirectLinkReset.tearDown(wifi, address, TeardownSite.KNOCK, "at=knock peer=unanswered")
        delay(PreflightLinkRepair.SETTLE_MS)
        true
    }

    private fun skipped(why: String): Boolean {
        IncidentJournal.record("knock_repair", "skip" to why)
        return false
    }
}
