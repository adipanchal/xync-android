package com.theadidev.xync.connection

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class HostPort(val host: String, val port: Int) {
    override fun toString() = if (host.contains(':')) "[$host]:$port" else "$host:$port"

    companion object {
        const val DEFAULT_PORT = 52100

        /** "192.168.1.5", "mac.tailnet.ts.net:52100", "[fd00::1]:52100" */
        fun parse(text: String): HostPort? {
            val t = text.trim()
            if (t.isEmpty()) return null
            if (t.startsWith("[")) {
                val end = t.indexOf(']').takeIf { it > 0 } ?: return null
                val port = t.substring(end + 1).removePrefix(":").toIntOrNull() ?: DEFAULT_PORT
                return HostPort(t.substring(1, end), port)
            }
            val parts = t.split(':')
            return when (parts.size) {
                1 -> HostPort(t, DEFAULT_PORT)
                2 -> parts[1].toIntOrNull()?.takeIf { it in 1..65535 }?.let { HostPort(parts[0], it) }
                else -> HostPort(t, DEFAULT_PORT) // bare IPv6
            }
        }
    }
}

/** Non-secret connection settings: optional manual address and the last address that worked. */
class ConnectionSettings(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("xync_settings", Context.MODE_PRIVATE)
    private val _manual = MutableStateFlow(prefs.getString("manualAddress", null))
    val manualAddress: StateFlow<String?> = _manual

    fun setManualAddress(text: String?) {
        val v = text?.trim()?.takeIf { it.isNotEmpty() }
        prefs.edit().putString("manualAddress", v).apply()
        _manual.value = v
    }

    private val _paused = MutableStateFlow(prefs.getBoolean("paused", false))
    /** The user disconnected with the Quick Settings tile: stay off, also after a restart, until they reconnect. */
    val paused: StateFlow<Boolean> = _paused

    fun setPaused(v: Boolean) {
        prefs.edit().putBoolean("paused", v).apply()
        _paused.value = v
    }

    var clipboardEnabled: Boolean
        get() = prefs.getBoolean("clipboardEnabled", true)
        set(v) = prefs.edit().putBoolean("clipboardEnabled", v).apply()

    val manual: HostPort? get() = _manual.value?.let { HostPort.parse(it) }

    var lastWorking: HostPort?
        get() {
            val h = prefs.getString("lastHost", null) ?: return null
            return HostPort(h, prefs.getInt("lastPort", HostPort.DEFAULT_PORT))
        }
        set(v) {
            if (v == null) prefs.edit().remove("lastHost").remove("lastPort").apply()
            else prefs.edit().putString("lastHost", v.host).putInt("lastPort", v.port).apply()
        }
}
