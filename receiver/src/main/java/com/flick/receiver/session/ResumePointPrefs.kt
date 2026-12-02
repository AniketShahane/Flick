package com.flick.receiver.session

import android.content.Context

/** Where the TV keeps its [ResumePoints]. Excluded from backup and device transfer. */
class ResumePointPrefs(context: Context) : ResumePointStorage {
    private val prefs = context.applicationContext.getSharedPreferences(RESUME_PREFS, Context.MODE_PRIVATE)

    override fun load(): String? = prefs.getString(KEY_POINTS, null)

    override fun save(encoded: String) {
        prefs.edit().putString(KEY_POINTS, encoded).apply()
    }

    private companion object {
        const val RESUME_PREFS = "flick_resume"
        const val KEY_POINTS = "points_v1"
    }
}
