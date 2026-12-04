package com.theadidev.xync.clipboard

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle

/** Writes text from the Mac to the phone clipboard (allowed from the background). */
class AndroidClipboardIO(private val ctx: Context) : ClipboardIO {
    private val main = Handler(Looper.getMainLooper())

    override fun write(text: String) {
        main.post {
            val cm = ctx.getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("From Mac", text))
        }
    }
}

class PrefsClipStore(ctx: Context) : ClipStore {
    private val prefs = ctx.getSharedPreferences("xync_clipboard", Context.MODE_PRIVATE)
    override fun load(): Pair<String, Long>? = prefs.getString("hash", null)?.let { it to prefs.getLong("ts", 0) }
    override fun save(hash: String, ts: Long) {
        prefs.edit().putString("hash", hash).putLong("ts", ts).apply()
    }
}

/**
 * Reads the current clipboard text. Only works while one of our windows has focus
 * (Android ≥ 10). Returns null for empty, non-text or sensitive clips (password managers).
 */
fun readClipboardText(ctx: Context): String? {
    val cm = ctx.getSystemService(ClipboardManager::class.java)
    val clip = cm.primaryClip ?: return null
    if (isSensitive(clip.description)) return null
    if (clip.itemCount == 0) return null
    return clip.getItemAt(0).coerceToText(ctx)?.toString()?.takeIf { it.isNotEmpty() }
}

private fun isSensitive(d: ClipDescription?): Boolean {
    val extras: PersistableBundle = d?.extras ?: return false
    val key = if (Build.VERSION.SDK_INT >= 33) ClipDescription.EXTRA_IS_SENSITIVE else "android.content.extra.IS_SENSITIVE"
    return extras.getBoolean(key, false)
}
