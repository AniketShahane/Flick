package com.flick.sender.util

import androidx.annotation.VisibleForTesting

/**
 * `update_result` (log-upload contract §3), phone side: one line for each update attempt that
 * finished or failed, the phone's own ([PHONE_SELF]) and the phone sending the TV its build
 * ([TV_PUSH]). Build numbers are `-1` where unknown.
 */
object UpdateResults {

    const val EVENT = "update_result"

    const val PHONE_SELF = "phone_self"
    const val TV_PUSH = "tv_push"

    const val OK = "ok"
    const val NONE = "none"
    const val FAIL = "fail"

    @VisibleForTesting
    @Volatile
    var sink: (String, Array<out Pair<String, Any?>>) -> Unit = { event, fields -> IncidentJournal.record(event, *fields) }

    fun record(
        kind: String,
        step: String,
        result: String,
        fromCode: Long,
        toCode: Long,
        cause: String = NONE,
        vararg extra: Pair<String, Any?>,
    ) {
        val fields = arrayOf<Pair<String, Any?>>(
            "kind" to kind,
            "step" to step,
            "result" to result,
            "from_code" to fromCode,
            "to_code" to toCode,
            "cause" to cause,
        ) + extra
        runCatching { sink(EVENT, fields) }
    }
}
