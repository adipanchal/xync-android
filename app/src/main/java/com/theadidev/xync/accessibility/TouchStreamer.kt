package com.theadidev.xync.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * Replays a live touch (down → moves → up) as one continued accessibility gesture
 * (PROTOCOL.md §6.9). A segment is dispatched only after the previous one completed; moves that
 * arrive meanwhile are merged into the next segment, so the finger follows the mouse closely
 * without piling up delay.
 */
class TouchStreamer(private val service: AccessibilityService) {
    private val main = Handler(Looper.getMainLooper())
    private var stroke: StrokeDescription? = null   // last dispatched segment (willContinue = true)
    private var at: Pair<Float, Float>? = null      // where that segment ended
    private var target: Pair<Float, Float>? = null  // newest position from the Mac
    private var lifting = false
    private var busy = false
    private var lastAt = 0L

    /** Must be called on the main thread. */
    fun down(x: Float, y: Float) {
        stroke = null; at = null; lifting = false
        target = x to y
        val path = Path().apply { moveTo(x, y); lineTo(x + 0.5f, y) } // a zero-length path isn't allowed
        dispatch(StrokeDescription(path, 0, 1, true), x + 0.5f to y)
    }

    fun move(x: Float, y: Float) {
        if (stroke == null && !busy) { down(x, y); return }
        target = x to y
        pump()
    }

    fun up(x: Float, y: Float) {
        if (stroke == null && !busy) { down(x, y) }
        target = x to y
        lifting = true
        pump()
    }

    private fun pump() {
        if (busy) return
        val prev = stroke ?: return
        val from = at ?: return
        val to = target ?: return
        if (!lifting && to == from) return
        val path = Path().apply { moveTo(from.first, from.second); lineTo(to.first, to.second) }
        val elapsed = (SystemClock.uptimeMillis() - lastAt).coerceIn(8, 50)
        val next = prev.continueStroke(path, 0, elapsed, !lifting)
        if (lifting) { stroke = null; lifting = false }
        dispatch(next, to)
    }

    private fun dispatch(s: StrokeDescription, end: Pair<Float, Float>) {
        busy = true
        lastAt = SystemClock.uptimeMillis()
        val ok = service.dispatchGesture(GestureDescription.Builder().addStroke(s).build(), object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) { main.post { busy = false; pump() } }
            override fun onCancelled(gestureDescription: GestureDescription?) { main.post { busy = false; stroke = null; at = null } }
        }, main)
        if (ok && s.willContinue()) { stroke = s; at = end } else if (!ok) { busy = false; stroke = null; at = null }
    }
}
