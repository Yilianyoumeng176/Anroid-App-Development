package com.example.facedetectdemo

import android.content.Context

object AppPreferences {
    private const val PREF = "app_prefs"
    private const val KEY_DUAL_PROCESS = "dual_process_enabled"

    fun isDualProcessEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getBoolean(KEY_DUAL_PROCESS, false)

    fun setDualProcessEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_DUAL_PROCESS, enabled).apply()
    }
}