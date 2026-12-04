package com.theadidev.xync.wallpaper

import com.theadidev.xync.connection.Feature
import com.theadidev.xync.connection.FeatureResult
import com.theadidev.xync.protocol.Msg
import com.theadidev.xync.protocol.Wallpaper
import com.theadidev.xync.protocol.WallpaperChanged
import com.theadidev.xync.protocol.WallpaperGet
import com.theadidev.xync.protocol.WallpaperMac
import java.util.concurrent.Executor
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Reads the phone's wallpaper and screen size (Android implementation: AndroidWallpaper). */
interface WallpaperSource {
    sealed interface Picture {
        /** A JPEG that already meets §6.13 (longer side ≤ 800 px, ≤ 300 KiB). */
        class Jpeg(val bytes: ByteArray, val width: Int, val height: Int) : Picture
        data object Denied : Picture
        data object Unavailable : Picture
    }

    /** The full display in portrait (shorter side first), in pixels. */
    fun screenSize(): Pair<Int, Int>
    fun picture(): Picture
    /** Whether Android lets us read the real wallpaper now. */
    fun canRead(): Boolean = true
}

/** Wallpapers (PROTOCOL.md §6.13): answers wallpaper.get with one JPEG payload, and receives the Mac's desktop picture. Pure JVM. */
class WallpaperSync(
    private val sendPayload: (Msg, ByteArray) -> Boolean,
    private val worker: Executor,
    private val source: WallpaperSource,
    private val timer: ScheduledExecutorService? = null,
    /** The Mac's desktop picture as JPEG, null when it has none to show (on [worker]). */
    private val onMac: (ByteArray?) -> Unit = {},
) : Feature {
    private var pending: ScheduledFuture<*>? = null
    private var couldRead: Boolean? = null

    /** The home-screen wallpaper changed: tell the Mac once things settle (Android reports one change several times). */
    @Synchronized fun changed() {
        pending?.cancel(false)
        pending = timer?.schedule({ sendPayload(WallpaperChanged(), ByteArray(0)) }, SETTLE_MS, TimeUnit.MILLISECONDS)
    }

    /** Call when the user may have changed Xync's access (back in the app): once the wallpaper
     *  can be read, the Mac is told to ask again, instead of keeping the placeholder. */
    @Synchronized fun recheckAccess() {
        val now = runCatching { source.canRead() }.getOrDefault(true)
        if (couldRead == false && now) changed()
        couldRead = now
    }

    override fun onMessage(msg: Msg, payload: ByteArray): FeatureResult {
        when (msg) {
            is WallpaperGet -> worker.execute { answer(msg) }
            is WallpaperMac -> worker.execute { onMac(payload.takeIf { it.isNotEmpty() }) }
            else -> return FeatureResult.NotMine
        }
        return FeatureResult.Handled()
    }

    private fun answer(m: WallpaperGet) {
        val (sw, sh) = runCatching { source.screenSize() }.getOrDefault(0 to 0)
        val pic = runCatching { source.picture() }.getOrNull()
        val reply = when (pic) {
            is WallpaperSource.Picture.Jpeg -> Wallpaper(m.id, sw, sh, pic.width, pic.height, payloadSize = pic.bytes.size) to pic.bytes
            WallpaperSource.Picture.Denied -> Wallpaper(m.id, sw, sh, error = "permission_denied", payloadSize = 0) to ByteArray(0)
            WallpaperSource.Picture.Unavailable -> Wallpaper(m.id, sw, sh, error = "unavailable", payloadSize = 0) to ByteArray(0)
            null -> Wallpaper(m.id, sw, sh, error = "failed", payloadSize = 0) to ByteArray(0)
        }
        sendPayload(reply.first, reply.second)
    }

    companion object {
        const val MAX_SIDE = 800
        const val SETTLE_MS = 2000L
        const val MAX_BYTES = 300 * 1024
    }
}
