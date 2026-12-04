package com.theadidev.xync.battery

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.core.content.ContextCompat

/** Reports battery level (0–100) and charging state whenever either changes (`battery`, P→M). */
class BatteryMonitor(private val ctx: Context, private val onChange: (level: Int, charging: Boolean) -> Unit) {
    private var last: Pair<Int, Boolean>? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = handle(intent)
    }

    fun start() {
        ContextCompat.registerReceiver(ctx, receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
            ?.let(::handle) // sticky: current value right away
    }

    fun stop() {
        runCatching { ctx.unregisterReceiver(receiver) }
    }

    private fun handle(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        if (level < 0 || scale <= 0) return
        val pct = (level * 100 / scale).coerceIn(0, 100)
        val charging = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        val now = pct to charging
        if (now == last) return
        last = now
        onChange(pct, charging)
    }
}
