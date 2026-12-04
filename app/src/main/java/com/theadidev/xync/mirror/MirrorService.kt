package com.theadidev.xync.mirror

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Log
import android.view.Display
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.theadidev.xync.R
import com.theadidev.xync.graph
import com.theadidev.xync.protocol.MirrorFrame
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "XyncMirror"

/**
 * Foreground service (type mediaProjection) that captures the screen, encodes H.264 and streams
 * mirror.frame messages. Started by MirrorConsentActivity with the consent result.
 */
class MirrorService : Service() {
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var codec: MediaCodec? = null
    private val running = AtomicBoolean(false)
    private val thread = HandlerThread("xync-mirror").apply { start() }
    private val handler = Handler(thread.looper)
    private var maxShort = 1080
    private var fps = 30
    private var size = 0 to 0
    private var config: ByteArray = ByteArray(0)
    private val bitrate = BitrateController()
    private val queue = FrameQueue { lowerBitrate() }
    private var senderThread: Thread? = null
    private var stopReason = "stopped"
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopReason = "user_stopped"; stopSelf(); return START_NOT_STICKY }
        val result = intent?.getIntExtra(EXTRA_RESULT, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION") val data: Intent? = intent?.getParcelableExtra(EXTRA_DATA)
        maxShort = intent?.getIntExtra(EXTRA_MAX_SHORT, 1080) ?: 1080
        fps = intent?.getIntExtra(EXTRA_FPS, 30) ?: 30
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        if (running.get()) return START_NOT_STICKY // already capturing (e.g. a second consent): keep going
        if (result != Activity.RESULT_OK || data == null) { stopSelf(); return START_NOT_STICKY }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val p = mpm.getMediaProjection(result, data)
        if (p == null) { stopSelf(); return START_NOT_STICKY }
        projection = p
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopReason = "user_stopped"; stopSelf() }
            override fun onCapturedContentResize(width: Int, height: Int) { handler.post { restartIfRotated() } }
        }, handler)
        running.set(true)
        instance = this
        wifiLock = getSystemService(android.net.wifi.WifiManager::class.java).createWifiLock(
            android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "xync-mirror",
        ).apply { setReferenceCounted(false); acquire() } // power saving adds 100–500 ms
        getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, handler)
        handler.post { startEncoder() }
        senderThread = Thread(::sendLoop, "xync-mirror-send").apply { start() }
        return START_NOT_STICKY
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) { if (displayId == Display.DEFAULT_DISPLAY) restartIfRotated() }
    }

    private fun screenSize(): Point {
        val p = Point()
        @Suppress("DEPRECATION") getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealSize(p)
        return p
    }

    private fun restartIfRotated() {
        if (!running.get()) return
        val s = screenSize()
        val want = MirrorMath.encodeSize(s.x, s.y, maxShort)
        if (want != size) {
            Log.i(TAG, "screen changed to ${s.x}x${s.y}: re-encoding at $want")
            releaseEncoder()
            startEncoder()
        }
    }

    private fun startEncoder() {
        val p = projection ?: return
        val s = screenSize()
        size = MirrorMath.encodeSize(s.x, s.y, maxShort)
        val (w, h) = size
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate.bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 500_000) // keep the stream alive on a still screen
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
            setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42)
            // low latency (§6.9): real-time priority, no B-frames, output every frame right away
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LATENCY, 1)
        }
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = c.createInputSurface()
        c.start()
        codec = c
        config = ByteArray(0)
        display = p.createVirtualDisplay("xync-mirror", w, h, resources.displayMetrics.densityDpi, 0, surface, null, handler)
        Log.i(TAG, "encoding ${w}x$h @ ${fps}fps, ${bitrate.bitrate / 1000} kbit/s")
        graph.mirror.let { if (it.active) it.configChanged(w, h) else it.captureStarted(w, h) }
        Thread({ drain(c) }, "xync-mirror-enc").start()
    }

    private fun drain(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running.get() && codec === c) {
            val idx = try { c.dequeueOutputBuffer(info, 100_000) } catch (e: IllegalStateException) { break }
            when {
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val f = c.outputFormat
                    val sps = f.getByteBuffer("csd-0")?.let { ByteArray(it.remaining()).also { b -> it.get(b) } } ?: ByteArray(0)
                    val pps = f.getByteBuffer("csd-1")?.let { ByteArray(it.remaining()).also { b -> it.get(b) } } ?: ByteArray(0)
                    config = sps + pps
                }
                idx >= 0 -> {
                    val buf = c.getOutputBuffer(idx)
                    if (buf != null && info.size > 0) {
                        val bytes = ByteArray(info.size).also { buf.position(info.offset); buf.get(it) }
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                            config = bytes
                        } else {
                            val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                            queue.offer(EncodedFrame(key, info.presentationTimeUs, if (key) config + bytes else bytes))
                        }
                    }
                    runCatching { c.releaseOutputBuffer(idx, false) }
                }
            }
        }
    }

    private fun sendLoop() {
        var failures = 0
        var lastTick = System.currentTimeMillis()
        var sent = 0
        while (running.get()) {
            val f = queue.take(500)
            val now = System.currentTimeMillis()
            if (now - lastTick > 1000) {
                bitrate.tick()?.let { setBitrate(it) }
                graph.mirror.refreshControl()
                if (sent > 0) Log.d(TAG, "sent $sent frames/s, dropped ${queue.dropped}, ${bitrate.bitrate / 1000} kbit/s")
                sent = 0; lastTick = now
            }
            if (f == null) continue
            if (graph.connection.sendNow(MirrorFrame(f.keyframe, f.ptsUs, f.data.size), f.data)) {
                failures = 0; sent++
            } else if (++failures > 30) {
                stopReason = "disconnected"; Log.i(TAG, "connection gone: stopping"); handler.post { stopSelf() }; return
            }
        }
    }

    private fun lowerBitrate() {
        setBitrate(bitrate.onBacklog())
        requestKeyframe()
    }

    private fun setBitrate(bps: Int) {
        runCatching { codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bps) }) }
    }

    fun requestKeyframe() {
        runCatching { codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
    }

    private fun releaseEncoder() {
        val c = codec
        codec = null
        runCatching { display?.release() }
        display = null
        runCatching { c?.stop() }
        runCatching { c?.release() }
        queue.clear()
    }

    override fun onDestroy() {
        running.set(false)
        runCatching { wifiLock?.release() }
        runCatching { getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener) }
        releaseEncoder()
        runCatching { projection?.stop() }
        projection = null
        instance = null
        graph.mirror.captureStopped(stopReason)
        Thread { graph.controlAccess.mirroringStopped() }.start() // remote control off again (UPI apps)
        thread.quitSafely()
        super.onDestroy()
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Screen mirroring", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0, Intent(this, MirrorService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_xync)
            .setContentTitle("Mirroring to your Mac")
            .setContentText("Your screen is visible on the Mac")
            .setOngoing(true).setSilent(true)
            .addAction(0, "Stop", stop)
            .build()
    }

    companion object {
        const val EXTRA_RESULT = "result"
        const val EXTRA_DATA = "data"
        const val EXTRA_MAX_SHORT = "maxShort"
        const val EXTRA_FPS = "fps"
        const val ACTION_STOP = "com.theadidev.xync.MIRROR_STOP"
        private const val CHANNEL = "mirror"
        private const val NOTIFICATION_ID = 3
        @Volatile var instance: MirrorService? = null
            private set

        fun stop(ctx: Context) {
            instance?.let { ctx.startService(Intent(ctx, MirrorService::class.java).setAction(ACTION_STOP)) }
        }
    }
}
