package com.theadidev.xync.files

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.theadidev.xync.graph
import com.theadidev.xync.ui.AlertAction
import com.theadidev.xync.ui.ProgressLine
import com.theadidev.xync.ui.XAlert
import com.theadidev.xync.ui.XyncTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Share target "Send to Mac". Copies the shared files into the app cache while this screen is
 * open (the read permission ends with it), then hands them to the transfer engine.
 */
class ShareFilesActivity : ComponentActivity() {
    private var label by mutableStateOf("Preparing…")
    private var progress by mutableFloatStateOf(0f)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uris = streams(intent)
        if (uris.isEmpty()) {
            // plain text shared to "Send to Mac": put it on the Mac's clipboard instead
            val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
            com.theadidev.xync.clipboard.ClipboardReaderActivity.toast(this, graph.clipboard.sendLocal(text))
            finish(); return
        }
        setContent {
            XyncTheme {
                XAlert("Sending to Mac", onDismiss = {}, centered = true, confirm = AlertAction("Cancel") { finish() }) {
                    Text(label)
                    ProgressLine(progress, Modifier.padding(vertical = 4.dp))
                }
            }
        }
        lifecycleScope.launch {
            var sent = 0
            for ((n, uri) in uris.withIndex()) {
                label = "Preparing ${n + 1} of ${uris.size}…"
                val src = withContext(Dispatchers.IO) {
                    runCatching {
                        CachedSource.copyFrom(this@ShareFilesActivity, uri) { done, total ->
                            if (total > 0) progress = (n + done.toFloat() / total) / uris.size
                        }
                    }.getOrNull()
                }
                if (src != null) { graph.files.send(src); sent++ }
            }
            val connected = graph.connection.isConnected
            Toast.makeText(
                this@ShareFilesActivity,
                if (sent == 0) "Couldn't read the file" else if (connected) "Sending $sent file${if (sent > 1) "s" else ""} to Mac"
                else "Mac not connected — sends when it reconnects (within 2 minutes)",
                Toast.LENGTH_SHORT,
            ).show()
            finish()
        }
    }

    companion object {
        @Suppress("DEPRECATION")
        fun streams(intent: Intent): List<Uri> = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(
                if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else intent.getParcelableExtra(Intent.EXTRA_STREAM),
            )
            Intent.ACTION_SEND_MULTIPLE ->
                (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)).orEmpty()
            else -> emptyList()
        }
    }
}
