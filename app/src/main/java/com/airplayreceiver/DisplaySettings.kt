package com.airplayreceiver

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Whether the mirrored screen appears in a floating window over other apps or full screen. */
object DisplaySettings {
    private const val KEY_FLOATING = "floating_window"

    private val _floating = MutableStateFlow(true)
    val floating: StateFlow<Boolean> = _floating

    /** "Display over other apps", which the floating window needs. */
    private val _overlayAllowed = MutableStateFlow(false)
    val overlayAllowed: StateFlow<Boolean> = _overlayAllowed

    fun init(context: Context) {
        _floating.value = prefs(context).getBoolean(KEY_FLOATING, true)
        refreshPermission(context)
    }

    fun setFloating(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_FLOATING, on).apply()
        _floating.value = on
    }

    fun refreshPermission(context: Context) {
        _overlayAllowed.value = Settings.canDrawOverlays(context)
    }

    fun overlayPermissionIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))

    private fun prefs(context: Context) = context.getSharedPreferences("airplay", Context.MODE_PRIVATE)
}
