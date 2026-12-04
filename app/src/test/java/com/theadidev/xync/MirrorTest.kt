package com.theadidev.xync

import com.theadidev.xync.connection.FeatureResult
import com.theadidev.xync.mirror.BitrateController
import com.theadidev.xync.mirror.EncodedFrame
import com.theadidev.xync.mirror.FrameQueue
import com.theadidev.xync.mirror.InputInjector
import com.theadidev.xync.mirror.MirrorMath
import com.theadidev.xync.mirror.MirrorPlatform
import com.theadidev.xync.mirror.MirrorSync
import com.theadidev.xync.protocol.Ack
import com.theadidev.xync.protocol.InputKey
import com.theadidev.xync.protocol.InputSwipe
import com.theadidev.xync.protocol.InputTap
import com.theadidev.xync.protocol.MirrorConfig
import com.theadidev.xync.protocol.MirrorKeyframe
import com.theadidev.xync.protocol.MirrorStart
import com.theadidev.xync.protocol.MirrorStop
import com.theadidev.xync.protocol.Msg
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MirrorTest {
    private val sent = mutableListOf<Msg>()
    private val calls = mutableListOf<String>()
    private val platform = object : MirrorPlatform {
        override fun requestConsent(maxShortSide: Int, fps: Int) { calls += "consent $maxShortSide $fps" }
        override fun stopCapture() { calls += "stop" }
        override fun requestKeyframe() { calls += "keyframe" }
    }
    private val injector = object : InputInjector {
        var on = true
        override val available get() = on
        override fun tap(x: Double, y: Double) { calls += "tap $x $y" }
        override fun swipe(x1: Double, y1: Double, x2: Double, y2: Double, durationMs: Int) { calls += "swipe $durationMs" }
        override fun key(key: String) { calls += "key $key" }
        override fun touch(action: String, x: Double, y: Double) { calls += "touch $action $x $y" }
    }
    private val mirror = MirrorSync({ sent += it; true }, platform, injector)

    @Test
    fun startAsksConsentThenSendsConfigBeforeTheAck() {
        val start = MirrorStart(maxHeight = 720, fps = 24)
        assertEquals(FeatureResult.Deferred, mirror.onMessage(start, ByteArray(0)))
        assertEquals(listOf("consent 720 24"), calls)
        mirror.consentResult(true)
        mirror.captureStarted(880, 1920)
        assertEquals(MirrorConfig(880, 1920, true).copy(id = "", ts = 0), (sent[0] as MirrorConfig).copy(id = "", ts = 0))
        val ack = sent[1] as Ack
        assertEquals(start.id, ack.refId); assertTrue(ack.ok)
        // a second start while running
        assertEquals("busy", (mirror.onMessage(MirrorStart(), ByteArray(0)) as FeatureResult.Handled).ack!!.error)
    }

    @Test
    fun declinedConsentIsRejected() {
        val start = MirrorStart()
        mirror.onMessage(start, ByteArray(0))
        mirror.consentResult(false)
        val ack = sent.single() as Ack
        assertEquals(start.id, ack.refId); assertFalse(ack.ok); assertEquals("rejected", ack.error)
        assertFalse(mirror.active)
    }

    @Test
    fun inputOnlyWhileMirroringAndClamped() {
        mirror.onMessage(InputTap(0.5, 0.5), ByteArray(0))
        assertTrue(calls.isEmpty())
        mirror.onMessage(MirrorStart(), ByteArray(0)); mirror.captureStarted(880, 1920); calls.clear()
        mirror.onMessage(InputTap(1.5, -1.0), ByteArray(0))
        mirror.onMessage(InputSwipe(0.5, 0.8, 0.5, 0.2, 99_999), ByteArray(0))
        mirror.onMessage(InputKey("home"), ByteArray(0))
        mirror.onMessage(MirrorKeyframe(), ByteArray(0))
        assertEquals(listOf("tap 1.0 0.0", "swipe 10000", "key home", "keyframe"), calls)
    }

    @Test
    fun liveTouchIsForwardedOnlyWhileMirroring() {
        mirror.onMessage(com.theadidev.xync.protocol.InputTouch("down", 0.5, 0.5), ByteArray(0))
        assertTrue(calls.isEmpty())
        mirror.onMessage(MirrorStart(), ByteArray(0)); mirror.captureStarted(880, 1920); calls.clear()
        mirror.onMessage(com.theadidev.xync.protocol.InputTouch("down", 0.5, 0.5), ByteArray(0))
        mirror.onMessage(com.theadidev.xync.protocol.InputTouch("move", 0.5, 2.0), ByteArray(0))
        mirror.onMessage(com.theadidev.xync.protocol.InputTouch("bogus", 0.1, 0.1), ByteArray(0))
        mirror.onMessage(com.theadidev.xync.protocol.InputTouch("up", 0.5, 0.9), ByteArray(0))
        assertEquals(listOf("touch down 0.5 0.5", "touch move 0.5 1.0", "touch up 0.5 0.9"), calls)
    }

    @Test
    fun stopFromEitherSide() {
        mirror.onMessage(MirrorStart(), ByteArray(0)); mirror.captureStarted(880, 1920); sent.clear()
        mirror.onMessage(MirrorStop(), ByteArray(0))
        assertTrue(calls.contains("stop"))
        mirror.captureStopped("user_stopped") // the service's onDestroy after the Mac's stop: no echo
        assertTrue(sent.isEmpty())
        mirror.onMessage(MirrorStart(), ByteArray(0)); mirror.captureStarted(880, 1920); sent.clear()
        mirror.captureStopped("user_stopped")    // phone user tapped Stop sharing
        assertEquals("user_stopped", (sent.single() as MirrorStop).reason)
    }

    @Test
    fun canControlReflectsTheAccessibilityService() {
        injector.on = false
        mirror.onMessage(MirrorStart(), ByteArray(0)); mirror.captureStarted(720, 1280)
        assertEquals(false, (sent[0] as MirrorConfig).canControl)
    }

    @Test
    fun controlBecomingAvailableResendsTheConfig() {
        injector.on = false
        mirror.onMessage(MirrorStart(), ByteArray(0)); mirror.captureStarted(880, 1920); sent.clear()
        mirror.refreshControl(); assertTrue(sent.isEmpty())
        injector.on = true
        mirror.refreshControl()
        assertEquals(true, (sent.single() as MirrorConfig).canControl)
    }

    @Test
    fun encodeSizeKeepsAspectAndLimits() {
        assertEquals(880 to 1920, MirrorMath.encodeSize(1080, 2340))
        assertEquals(1920 to 880, MirrorMath.encodeSize(2340, 1080))
        assertEquals(720 to 1280, MirrorMath.encodeSize(720, 1280))
        assertEquals(720 to 1552, MirrorMath.encodeSize(1080, 2340, maxShort = 720))
        assertEquals(0f to 0f, MirrorMath.toPixels(-1.0, 0.0, 1080, 2340))
        assertEquals(1079f to 2339f, MirrorMath.toPixels(1.0, 1.0, 1080, 2340))
    }

    @Test
    fun bitrateDropsOnBacklogAndRecoversSlowly() {
        var now = 0L
        val b = BitrateController(start = 6_000_000, clock = { now })
        assertEquals(4_500_000, b.onBacklog())
        now += 4_000; assertNull(b.tick())
        now += 2_000; assertEquals(4_950_000, b.tick())
        now += 1_000; assertNull(b.tick())          // at most every 5 s
        repeat(20) { b.onBacklog() }
        assertEquals(1_000_000, b.bitrate)           // floor
    }

    @Test
    fun frameQueueDropsBacklogUntilNextKeyframe() {
        var backlogs = 0
        val q = FrameQueue(maxBacklog = 3) { backlogs++ } // explicit 3 to keep the scenario readable
        fun f(key: Boolean, n: Int = 10) = EncodedFrame(key, 0, ByteArray(n))
        q.offer(f(true)); q.offer(f(false)); q.offer(f(false))
        q.offer(f(false))                                  // 4 queued > 3: all dropped
        assertEquals(1, backlogs)
        assertNull(q.take(1))
        q.offer(f(false))                                  // still waiting for a keyframe
        assertNull(q.take(1))
        q.offer(f(true)); q.offer(f(false))
        assertTrue(q.take(1)!!.keyframe)
        assertFalse(q.take(1)!!.keyframe)
        q.offer(f(true, n = 2_000_000))                    // too big for one frame: dropped
        assertEquals(2, backlogs)
        assertNull(q.take(1))
    }
}
