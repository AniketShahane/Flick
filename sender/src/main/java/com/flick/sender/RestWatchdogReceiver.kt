package com.flick.sender

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import com.flick.sender.net.CastRestBridge
import com.flick.sender.net.RestPolicy
import com.flick.sender.util.FlickLog

/**
 * The rest watchdog: a dead-man alarm for a cast whose locks rest
 * ([com.flick.sender.net.RestPolicy]). While the phone sleeps its own timers do not run, so a
 * broken path to the TV, or a TV whose end of the control socket died, would go unnoticed
 * until the TV ended its orphaned cast (it holds one only ten minutes).
 *
 * [CastServerService] arms it when the locks rest and pushes it back on every TV frame that
 * keeps the rest, so in a healthy rest the TV's ten-second frames keep it from ever firing.
 * When the frames stop it fires, the locks come back with [com.flick.sender.net.WakeReason.TV_QUIET],
 * and the link watches resume and repair or reconnect well inside the TV's hold.
 *
 * Inexact on purpose: this app holds no exact-alarm permission. AOSP delivers an inexact
 * one-shot alarm within 0.75 x its delay after the trigger, about 30 to 53 s here, but the
 * documentation promises only "within one hour". A wake keeps the cast awake for at least
 * [RestPolicy.REST_AFTER_MS], longer than Doze's allow-while-idle spacing (about nine
 * minutes), so that quota cannot hold back the next rest's alarm.
 *
 * Not exported and never starts the service: in a recreated process the bridge is inert and
 * the broadcast does nothing.
 */
class RestWatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // The retake runs asynchronously on the service's scope; this keeps the CPU up for it.
        runCatching {
            context.getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
                ?.apply { setReferenceCounted(false) }
                ?.acquire(WAKE_HOLD_MS)
        }.onFailure { FlickLog.w("cast", "rest watchdog wake lock failed err=${it.javaClass.simpleName}") }
        CastRestBridge.tvQuiet(SystemClock.elapsedRealtime())
    }

    companion object {
        private const val REQUEST_CODE = 7
        private const val WAKE_LOCK_TAG = "flick:rest-watchdog"
        private const val WAKE_HOLD_MS = 10_000L

        /** Arm, or push back, the one watchdog alarm: the same PendingIntent replaces it. */
        fun arm(context: Context): Boolean = runCatching {
            val alarms = context.getSystemService(AlarmManager::class.java) ?: return false
            alarms.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + RestPolicy.TV_QUIET_AFTER_MS,
                pendingIntent(context),
            )
            true
        }.getOrElse {
            FlickLog.w("cast", "rest watchdog arm failed err=${it.javaClass.simpleName}")
            false
        }

        fun cancel(context: Context) {
            runCatching {
                context.getSystemService(AlarmManager::class.java)?.cancel(pendingIntent(context))
            }.onFailure { FlickLog.w("cast", "rest watchdog cancel failed err=${it.javaClass.simpleName}") }
        }

        private fun pendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            Intent(context, RestWatchdogReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
