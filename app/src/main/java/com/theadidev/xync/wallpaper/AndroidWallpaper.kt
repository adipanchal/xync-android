package com.theadidev.xync.wallpaper

import android.Manifest
import android.app.WallpaperManager
import android.content.pm.PackageManager
import android.os.Environment
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** §6.13 on Android: the home-screen wallpaper via WallpaperManager, scaled and JPEG-encoded. */
class AndroidWallpaper(private val ctx: Context) : WallpaperSource {
    private companion object { const val TAG = "XyncWallpaper" }

    override fun screenSize(): Pair<Int, Int> {
        val wm = ctx.getSystemService(WindowManager::class.java)
        val (w, h) = if (Build.VERSION.SDK_INT >= 30) {
            wm.maximumWindowMetrics.bounds.let { it.width() to it.height() }
        } else {
            @Suppress("DEPRECATION") DisplayMetrics().also { wm.defaultDisplay.getRealMetrics(it) }.let { it.widthPixels to it.heightPixels }
        }
        return min(w, h) to max(w, h)
    }

    override fun picture(): WallpaperSource.Picture {
        val wm = WallpaperManager.getInstance(ctx)
        val live = wm.wallpaperInfo
        var denied = false
        fun <T> tryRead(what: String, block: () -> T?): T? = try {
            block().also { Log.d(TAG, "$what: ${if (it == null) "null" else describe(it)}") }
        } catch (e: SecurityException) { denied = true; Log.d(TAG, "$what: denied"); null } catch (e: Exception) { Log.d(TAG, "$what: $e"); null }

        Log.d(TAG, "live wallpaper: ${live?.component}")
        val file = tryRead("file(system)") { wm.getWallpaperFile(WallpaperManager.FLAG_SYSTEM)?.use { pfd -> decode(pfd.fileDescriptor) } }
        val drawable = tryRead("drawable") { wm.drawable?.let(::toBitmap) }
        // not when denied: the live wallpaper's preview is the app's stock picture, not what's on the screen
        val thumb = if (live != null && !denied) tryRead("live thumbnail") { live.loadThumbnail(ctx.packageManager)?.let(::toBitmap) } else null
        val pick = file ?: (if (live == null) drawable else null) ?: drawable ?: thumb
        return when {
            pick != null -> encode(pick)
            denied -> WallpaperSource.Picture.Denied // Android 13+: needs All files access
            else -> WallpaperSource.Picture.Unavailable
        }
    }

    /** Android 13+ hands out the wallpaper only with All files access; before that, storage access. */
    override fun canRead(): Boolean = when {
        Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager() -> true
        Build.VERSION.SDK_INT >= 33 -> false
        else -> ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    }

    /** Calls [onChange] when the home-screen wallpaper changes (no permission needed). */
    fun watch(onChange: () -> Unit) {
        val thread = HandlerThread("xync-wallpaper").apply { start() }
        val handler = Handler(thread.looper)
        runCatching {
            WallpaperManager.getInstance(ctx).addOnColorsChangedListener({ _, which ->
                if (which and WallpaperManager.FLAG_SYSTEM != 0) { Log.d(TAG, "colours changed"); onChange() }
            }, handler)
        }.onFailure { Log.w(TAG, "colours listener", it) }
        runCatching {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) { Log.d(TAG, "wallpaper broadcast"); onChange() }
            }
            @Suppress("DEPRECATION") // still sent, and catches a new picture with the same colours
            ContextCompat.registerReceiver(ctx, receiver, IntentFilter(Intent.ACTION_WALLPAPER_CHANGED), null, handler, ContextCompat.RECEIVER_EXPORTED)
        }.onFailure { Log.w(TAG, "wallpaper receiver", it) }
    }

    /** Size and average colour, to tell in the log which source is up to date. */
    private fun describe(o: Any) = if (o is Bitmap) "${o.width}x${o.height} avg " + runCatching {
        val soft = if (o.config == Bitmap.Config.HARDWARE) o.copy(Bitmap.Config.ARGB_8888, false) else o
        val small = Bitmap.createScaledBitmap(soft, 8, 8, true)
        val px = IntArray(64).also { small.getPixels(it, 0, 8, 0, 0, 8, 8) }
        "#%02x%02x%02x".format(px.sumOf { it shr 16 and 255 } / 64, px.sumOf { it shr 8 and 255 } / 64, px.sumOf { it and 255 } / 64)
    }.getOrDefault("?") else o.javaClass.simpleName

    /** Decodes a wallpaper file at roughly 2× the size we send (saves memory on 4K wallpapers). */
    private fun decode(fd: java.io.FileDescriptor): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFileDescriptor(fd, null, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= WallpaperSync.MAX_SIDE * 2) sample *= 2
        android.system.Os.lseek(fd, 0, android.system.OsConstants.SEEK_SET)
        return BitmapFactory.decodeFileDescriptor(fd, null, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    private fun toBitmap(d: Drawable): Bitmap? {
        if (d is BitmapDrawable && d.bitmap != null) return d.bitmap
        val w = d.intrinsicWidth.takeIf { it > 0 } ?: return null
        val h = d.intrinsicHeight.takeIf { it > 0 } ?: return null
        val scale = min(1f, WallpaperSync.MAX_SIDE.toFloat() / max(w, h))
        val b = Bitmap.createBitmap((w * scale).roundToInt().coerceAtLeast(1), (h * scale).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        d.setBounds(0, 0, b.width, b.height)
        d.draw(Canvas(b))
        return b
    }

    private fun encode(src: Bitmap): WallpaperSource.Picture {
        val scale = min(1f, WallpaperSync.MAX_SIDE.toFloat() / max(src.width, src.height))
        val b = if (scale < 1f) Bitmap.createScaledBitmap(src, (src.width * scale).roundToInt().coerceAtLeast(1), (src.height * scale).roundToInt().coerceAtLeast(1), true) else src
        for (q in intArrayOf(85, 75, 65, 50, 35)) {
            val out = ByteArrayOutputStream()
            b.compress(Bitmap.CompressFormat.JPEG, q, out)
            if (out.size() <= WallpaperSync.MAX_BYTES) return WallpaperSource.Picture.Jpeg(out.toByteArray(), b.width, b.height)
        }
        return WallpaperSource.Picture.Unavailable
    }
}
