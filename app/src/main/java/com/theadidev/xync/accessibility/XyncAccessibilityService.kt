package com.theadidev.xync.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import com.theadidev.xync.clipboard.ClipboardReaderActivity
import com.theadidev.xync.graph

/**
 * Xync's accessibility service.
 * - M3: notices taps on "Copy"/"Cut" in any app and then reads the clipboard through
 *   [ClipboardReaderActivity] (Android only lets a focused app read it). It reads only the label
 *   of the tapped button, nothing on screen.
 * - M8: performs taps, swipes and Back/Home/Recents sent from the Mac while mirroring.
 */
class XyncAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    private fun screen(): android.graphics.Point {
        val p = android.graphics.Point()
        @Suppress("DEPRECATION")
        getSystemService(android.hardware.display.DisplayManager::class.java).getDisplay(android.view.Display.DEFAULT_DISPLAY).getRealSize(p)
        return p
    }

    /** x/y normalized 0–1 (PROTOCOL.md §6.9). */
    fun gesture(x1: Double, y1: Double, x2: Double, y2: Double, durationMs: Long) {
        val s = screen()
        val (ax, ay) = com.theadidev.xync.mirror.MirrorMath.toPixels(x1, y1, s.x, s.y)
        val (bx, by) = com.theadidev.xync.mirror.MirrorMath.toPixels(x2, y2, s.x, s.y)
        val path = android.graphics.Path().apply { moveTo(ax, ay); lineTo(bx, by) }
        val stroke = android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, durationMs.coerceIn(1, 10_000))
        dispatchGesture(android.accessibilityservice.GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    private val touch by lazy { TouchStreamer(this) }

    /** Live touch from the Mac (down/move/up), coordinates 0–1. */
    fun touch(action: String, x: Double, y: Double) {
        val s = screen()
        val (px, py) = com.theadidev.xync.mirror.MirrorMath.toPixels(x, y, s.x, s.y)
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            when (action) {
                "down" -> touch.down(px, py)
                "move" -> touch.move(px, py)
                "up" -> touch.up(px, py)
            }
        }
    }

    fun key(key: String) {
        performGlobalAction(
            when (key) {
                "back" -> GLOBAL_ACTION_BACK
                "home" -> GLOBAL_ACTION_HOME
                "recents" -> GLOBAL_ACTION_RECENTS
                else -> return
            },
        )
    }

    private val handler = Handler(Looper.getMainLooper())
    private var lastTrigger = 0L
    private val labels by lazy {
        setOf("copy", "cut", getString(android.R.string.copy).lowercase(), getString(android.R.string.cut).lowercase())
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_VIEW_CLICKED) return
        if (event.packageName == packageName) return
        if (!graph.clipboard.enabled.value) return
        val words = (event.text.map { it.toString() } + listOfNotNull(event.contentDescription?.toString()))
            .map { it.trim().lowercase() }
        if (words.none { w -> labels.any { l -> w == l || w.startsWith("$l ") } }) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastTrigger < 700) return
        lastTrigger = now
        // give the app a moment to put the text on the clipboard
        handler.postDelayed({
            runCatching { startActivity(ClipboardReaderActivity.intent(this, ClipboardReaderActivity.SOURCE_COPY)) }
        }, 250)
    }

    override fun onInterrupt() {}

    companion object {
        @Volatile var instance: XyncAccessibilityService? = null
            private set

        fun isEnabled(ctx: Context): Boolean {
            val me = ComponentName(ctx, XyncAccessibilityService::class.java).flattenToString()
            val list = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            return list.split(':').any { it.equals(me, ignoreCase = true) }
        }
    }
}

/** InputInjector backed by the accessibility service (no-op while it's off). */
object AccessibilityInjector : com.theadidev.xync.mirror.InputInjector {
    override val available: Boolean get() = XyncAccessibilityService.instance != null
    override fun tap(x: Double, y: Double) { XyncAccessibilityService.instance?.gesture(x, y, x, y, 50) }
    override fun swipe(x1: Double, y1: Double, x2: Double, y2: Double, durationMs: Int) {
        XyncAccessibilityService.instance?.gesture(x1, y1, x2, y2, durationMs.toLong())
    }
    override fun key(key: String) { XyncAccessibilityService.instance?.key(key) }
    override fun touch(action: String, x: Double, y: Double) { XyncAccessibilityService.instance?.touch(action, x, y) }
}
