package com.freeroot.zapret.engine.dpi

import android.content.Context

internal object RustPreference {
    private const val KEY = "rust_auto"
    private fun store(context: Context) =
        context.getSharedPreferences("dpi_engine", Context.MODE_PRIVATE)

    fun enabled(context: Context) = RustProxy.available && store(context).getBoolean(KEY, false)

    fun set(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY, enabled).apply()
    }
}
