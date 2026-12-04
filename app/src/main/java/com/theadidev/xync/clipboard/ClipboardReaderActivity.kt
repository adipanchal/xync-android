package com.theadidev.xync.clipboard

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.theadidev.xync.graph

/**
 * Invisible activity: Android only lets the focused app read the clipboard, so this window takes
 * focus for a moment, reads the clipboard, hands it to [ClipboardSync] and closes.
 */
class ClipboardReaderActivity : Activity() {
    private var done = false
    private val source by lazy { intent.getStringExtra(EXTRA_SOURCE) ?: SOURCE_COPY }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Handler(Looper.getMainLooper()).postDelayed({ if (!done) finish() }, 1500)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || done) return
        done = true
        val text = readClipboardText(this)
        val result = graph.clipboard.sendLocal(text)
        android.util.Log.i("XyncClipboard", "reader ($source): read ${text?.length ?: 0} chars -> $result")
        if (source == SOURCE_TILE) toast(this, result)
        finish()
        overridePendingTransition(0, 0)
    }

    companion object {
        const val EXTRA_SOURCE = "source"
        const val SOURCE_COPY = "copy"
        const val SOURCE_TILE = "tile"

        fun intent(ctx: Context, source: String): Intent =
            Intent(ctx, ClipboardReaderActivity::class.java)
                .putExtra(EXTRA_SOURCE, source)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)

        fun toast(ctx: Context, r: ClipboardSync.SendResult) {
            val text = when (r) {
                ClipboardSync.SendResult.SENT -> "Clipboard sent to Mac"
                ClipboardSync.SendResult.OFFLINE -> "Mac not connected — it gets the clipboard when it reconnects"
                ClipboardSync.SendResult.DUPLICATE -> "The Mac already has this text"
                ClipboardSync.SendResult.EMPTY -> "Clipboard is empty (or holds a password)"
                ClipboardSync.SendResult.TOO_LARGE -> "Clipboard is too large (max 256 KB)"
                ClipboardSync.SendResult.DISABLED -> "Clipboard sync is off in Xync settings"
            }
            Toast.makeText(ctx, text, Toast.LENGTH_SHORT).show()
        }
    }
}
