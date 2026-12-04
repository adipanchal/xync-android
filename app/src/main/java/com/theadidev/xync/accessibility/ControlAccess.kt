package com.theadidev.xync.accessibility

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Keeps Xync's accessibility permission ("remote control") switched on only when needed.
 * Payment/UPI apps refuse to run while a non-Play-Store accessibility service is on, so by default
 * Xync turns it on when mirroring starts and off when it ends. Switching it needs the one-time
 * grant `adb shell pm grant com.theadidev.xync android.permission.WRITE_SECURE_SETTINGS`.
 */
class ControlAccess(private val ctx: Context) {
    enum class Mode { WHILE_MIRRORING, ALWAYS, OFF }

    private val prefs = ctx.getSharedPreferences("xync_control", Context.MODE_PRIVATE)
    private val component = ComponentName(ctx, XyncAccessibilityService::class.java).flattenToString()
    private val _mode = MutableStateFlow(runCatching { Mode.valueOf(prefs.getString("mode", null) ?: "") }.getOrDefault(Mode.WHILE_MIRRORING))
    val mode: StateFlow<Mode> = _mode
    @Volatile private var mirroring = false

    /** Xync may switch the permission itself (one-time grant done). */
    val canSwitch: Boolean
        get() = ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    val isOn: Boolean get() = XyncAccessibilityService.isEnabled(ctx)

    fun setMode(m: Mode) {
        prefs.edit().putString("mode", m.name).apply()
        _mode.value = m
        apply()
    }

    /** Bring the permission in line with the mode (call at start and after changes). */
    fun apply() {
        when (_mode.value) {
            Mode.ALWAYS -> switch(true)
            Mode.OFF -> switch(false)
            Mode.WHILE_MIRRORING -> switch(mirroring)
        }
    }

    /** Before asking for screen capture: turn control on and wait briefly until the service is bound. */
    fun mirroringStarting() {
        mirroring = true
        if (_mode.value != Mode.WHILE_MIRRORING || isOn) return
        if (switch(true)) {
            val until = System.currentTimeMillis() + 1500
            while (XyncAccessibilityService.instance == null && System.currentTimeMillis() < until) Thread.sleep(50)
        }
    }

    fun mirroringStopped() {
        mirroring = false
        if (_mode.value == Mode.WHILE_MIRRORING) switch(false)
    }

    private fun switch(on: Boolean): Boolean {
        if (on == isOn) return true
        if (!canSwitch) return false
        return runCatching {
            val cr = ctx.contentResolver
            val list = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
                .split(':').filter { it.isNotBlank() && !it.equals(component, ignoreCase = true) }
            val next = if (on) list + component else list
            Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, next.joinToString(":"))
            if (on) Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            Log.i("XyncControl", "remote control ${if (on) "on" else "off"}")
            true
        }.getOrElse { Log.w("XyncControl", "couldn't switch accessibility", it); false }
    }
}
