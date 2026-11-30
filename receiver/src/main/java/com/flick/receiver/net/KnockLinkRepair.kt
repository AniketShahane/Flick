package com.flick.receiver.net

import android.content.Context
import android.net.wifi.WifiManager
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
        !castActive &&
            (lastMediaByteAtMs == Long.MIN_VALUE || nowMs - lastMediaByteAtMs >= IdleLinkChecks.DELAYS_MS.first())

    /** True when a teardown was asked for and the link has had a moment to clear. */
    suspend fun run(context: Context, host: String, allowed: () -> Boolean): Boolean = withContext(Dispatchers.IO) {
        if (!allowed()) return@withContext false
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java) ?: return@withContext false
        if (!runCatching { wifi.isTdlsSupported }.getOrDefault(false)) return@withContext false
        val address = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return@withContext false
        if (DirectLinkReset.answers(address, PROBE_TIMEOUT_MS)) return@withContext false
        // The probe blocks for up to its timeout: a round stopped, or a cast adopted, inside it is seen here.
        currentCoroutineContext().ensureActive()
        if (!allowed()) return@withContext false
        DirectLinkReset.tearDown(wifi, address, TeardownSite.KNOCK, "at=knock peer=unanswered")
        delay(PreflightLinkRepair.SETTLE_MS)
        true
    }
}
