package com.theadidev.xync.mirror

import com.theadidev.xync.connection.Feature
import com.theadidev.xync.connection.FeatureResult
import com.theadidev.xync.protocol.Ack
import com.theadidev.xync.protocol.InputKey
import com.theadidev.xync.protocol.InputSwipe
import com.theadidev.xync.protocol.InputTap
import com.theadidev.xync.protocol.InputTouch
import com.theadidev.xync.protocol.MirrorConfig
import com.theadidev.xync.protocol.MirrorKeyframe
import com.theadidev.xync.protocol.MirrorStart
import com.theadidev.xync.protocol.MirrorStop
import com.theadidev.xync.protocol.Msg

/** Screen capture on the phone (Android implementation: AndroidMirror + MirrorService). */
interface MirrorPlatform {
    /** Ask the user for screen-capture consent (opens the system dialog / a notification). */
    fun requestConsent(maxShortSide: Int, fps: Int)
    fun stopCapture()
    fun requestKeyframe()
}

/** Gesture injection (Android implementation: XyncAccessibilityService). Coordinates 0–1. */
interface InputInjector {
    val available: Boolean
    fun tap(x: Double, y: Double)
    fun swipe(x1: Double, y1: Double, x2: Double, y2: Double, durationMs: Int)
    fun key(key: String)
    /** Live touch: action = down | move | up. */
    fun touch(action: String, x: Double, y: Double) {}
}

/**
 * Mirroring control (PROTOCOL.md §6.9). Pure JVM: consent → deferred ack, config, stop in both
 * directions, keyframe requests, input forwarding.
 */
class MirrorSync(
    private val send: (Msg) -> Boolean,
    @Volatile var platform: MirrorPlatform?,
    @Volatile var injector: InputInjector?,
) : Feature {
    @Volatile private var pendingStart: String? = null
    @Volatile var active = false
        private set

    override fun onMessage(msg: Msg, payload: ByteArray): FeatureResult = when (msg) {
        is MirrorStart -> {
            val p = platform
            when {
                p == null -> FeatureResult.Handled(Ack(msg.id, false, "unsupported"))
                active || pendingStart != null -> FeatureResult.Handled(Ack(msg.id, false, "busy"))
                else -> {
                    pendingStart = msg.id
                    p.requestConsent((msg.maxHeight ?: 1080).coerceIn(240, 2160), (msg.fps ?: 30).coerceIn(1, 60))
                    FeatureResult.Deferred // acked when frames flow or the user declines
                }
            }
        }
        is MirrorStop -> { if (active || pendingStart != null) { pendingStart = null; active = false; platform?.stopCapture() }; FeatureResult.Handled() }
        is MirrorKeyframe -> { if (active) platform?.requestKeyframe(); FeatureResult.Handled() }
        is InputTap -> { if (active) injector?.takeIf { it.available }?.tap(msg.x.c(), msg.y.c()); FeatureResult.Handled() }
        is InputSwipe -> {
            if (active) injector?.takeIf { it.available }?.swipe(msg.x1.c(), msg.y1.c(), msg.x2.c(), msg.y2.c(), msg.durationMs.coerceIn(1, 10_000))
            FeatureResult.Handled()
        }
        is InputKey -> { if (active) injector?.takeIf { it.available }?.key(msg.key); FeatureResult.Handled() }
        is InputTouch -> {
            if (active && msg.action in setOf("down", "move", "up")) injector?.takeIf { it.available }?.touch(msg.action, msg.x.c(), msg.y.c())
            FeatureResult.Handled()
        }
        else -> FeatureResult.NotMine
    }

    private fun Double.c() = coerceIn(0.0, 1.0)

    /** The user answered the consent dialog. */
    fun consentResult(granted: Boolean) {
        if (!granted) pendingStart?.let { send(Ack(it, false, "rejected")) }.also { pendingStart = null }
    }

    @Volatile private var lastConfig: Triple<Int, Int, Boolean>? = null

    private fun sendConfig(width: Int, height: Int) {
        val can = injector?.available == true
        lastConfig = Triple(width, height, can)
        send(MirrorConfig(width, height, canControl = can))
    }

    /** Re-announce the config if input became (un)available, e.g. the accessibility service connected late. */
    fun refreshControl() {
        val c = lastConfig ?: return
        if (active && (injector?.available == true) != c.third) sendConfig(c.first, c.second)
    }

    /** Capture runs: config first, then the ack (§6.9). */
    fun captureStarted(width: Int, height: Int) {
        active = true
        sendConfig(width, height)
        pendingStart?.let { send(Ack(it, true)) }
        pendingStart = null
    }

    /** Size changed (rotation). */
    fun configChanged(width: Int, height: Int) {
        if (active) sendConfig(width, height)
    }

    /** Capture ended on the phone (Stop sharing, lock, error). */
    fun captureStopped(reason: String) {
        val wasPending = pendingStart
        if (wasPending != null) { send(Ack(wasPending, false, "failed")); pendingStart = null }
        if (active) { active = false; send(MirrorStop(reason)) }
    }
}

/** Pure helpers (unit-tested). */
object MirrorMath {
    /** Shorter side ≤ maxShort, longer side ≤ maxLong, aspect kept, multiples of 16 (§6.9). */
    fun encodeSize(width: Int, height: Int, maxShort: Int = 1080, maxLong: Int = 1920): Pair<Int, Int> {
        val short = minOf(width, height).toDouble()
        val long = maxOf(width, height).toDouble()
        val scale = minOf(1.0, maxShort / short, maxLong / long)
        fun r16(v: Double) = maxOf(16, (v / 16).toInt() * 16)
        return r16(width * scale) to r16(height * scale)
    }

    /** Normalized → pixels on a screen of the given (current-orientation) size. */
    fun toPixels(x: Double, y: Double, screenW: Int, screenH: Int): Pair<Float, Float> =
        (x.coerceIn(0.0, 1.0) * (screenW - 1)).toFloat() to (y.coerceIn(0.0, 1.0) * (screenH - 1)).toFloat()
}

/** Adaptive bitrate (§6.9): −25% on backlog, +10% after 5 s without backlog. */
class BitrateController(
    start: Int = 6_000_000,
    private val min: Int = 1_000_000,
    private val max: Int = 12_000_000,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    @Volatile var bitrate = start
        private set
    private var lastBacklog = clock()
    private var lastRaise = clock()

    @Synchronized
    fun onBacklog(): Int {
        bitrate = maxOf(min, bitrate * 3 / 4)
        lastBacklog = clock()
        return bitrate
    }

    /** Call periodically; returns a new bitrate when it should go up. */
    @Synchronized
    fun tick(): Int? {
        val now = clock()
        if (bitrate >= max || now - lastBacklog < 5_000 || now - lastRaise < 5_000) return null
        bitrate = minOf(max, bitrate * 11 / 10)
        lastRaise = now
        return bitrate
    }
}

/** An encoded access unit (Annex-B; keyframes already carry SPS/PPS). */
class EncodedFrame(val keyframe: Boolean, val ptsUs: Long, val data: ByteArray)

/**
 * Frames waiting to be sent. If more than [maxBacklog] pile up (slow network), everything queued
 * is dropped and frames are skipped until the next keyframe (§6.9).
 */
class FrameQueue(private val maxBacklog: Int = 2, private val maxBytes: Int = 1_040_000, private val onBacklog: () -> Unit) {
    private val q = ArrayDeque<EncodedFrame>()
    private val lock = Object()
    private var waitingForKey = false
    var dropped = 0
        private set

    fun offer(f: EncodedFrame) = synchronized(lock) {
        if (f.data.size > maxBytes) { dropped++; waitingForKey = true; q.clear(); onBacklog(); return }
        if (waitingForKey && !f.keyframe) { dropped++; return }
        if (f.keyframe) waitingForKey = false
        q.addLast(f)
        if (q.size > maxBacklog) {
            dropped += q.size
            q.clear()
            waitingForKey = true
            onBacklog()
        }
        lock.notifyAll()
    }

    /** Blocks up to [timeoutMs]; null on timeout. */
    fun take(timeoutMs: Long): EncodedFrame? = synchronized(lock) {
        if (q.isEmpty()) lock.wait(timeoutMs)
        q.removeFirstOrNull()
    }

    fun clear() = synchronized(lock) { q.clear(); waitingForKey = false }
}
