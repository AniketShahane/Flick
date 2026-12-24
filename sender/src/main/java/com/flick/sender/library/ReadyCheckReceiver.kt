package com.flick.sender.library

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.flick.sender.FlickApplication
import com.flick.sender.util.FlickLog

/**
 * §8.1 ready mode's self-check: a repeating alarm that puts the doorbell back when ready mode
 * holds and nothing is listening — the process died and the platform did not restart the sticky
 * service, a start was refused, or a listener never came back.
 *
 * Inexact and not a wakeup alarm on purpose: it never wakes the phone, and runs the next time
 * something else has. An alarm outlives the process, so a process that died is started again
 * here. Armed only while ready mode holds; a check that finds it no longer holds cancels it.
 */
class ReadyCheckReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        (context.applicationContext as? FlickApplication)?.coordinator?.onReadySelfCheck()
    }

    companion object {
        private const val REQUEST_CODE = 9
        internal const val INTERVAL_MS = AlarmManager.INTERVAL_FIFTEEN_MINUTES

        /** Arm, or keep, the one repeating alarm: the same PendingIntent replaces it. */
        fun arm(context: Context) {
            runCatching {
                context.getSystemService(AlarmManager::class.java)?.setInexactRepeating(
                    AlarmManager.ELAPSED_REALTIME,
                    SystemClock.elapsedRealtime() + INTERVAL_MS,
                    INTERVAL_MS,
                    pendingIntent(context),
                )
            }.onFailure { FlickLog.w("library", "ready check arm failed err=${it.javaClass.simpleName}") }
        }

        fun cancel(context: Context) {
            runCatching {
                context.getSystemService(AlarmManager::class.java)?.cancel(pendingIntent(context))
            }.onFailure { FlickLog.w("library", "ready check cancel failed err=${it.javaClass.simpleName}") }
        }

        private fun pendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            Intent(context, ReadyCheckReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
