package com.theadidev.xync.debug

import android.app.Activity
import android.os.Bundle
import com.theadidev.xync.files.CachedSource
import com.theadidev.xync.graph
import java.io.File
import kotlin.concurrent.thread

/**
 * Debug-only: send a file from the app's external files dir to the Mac.
 * adb push big.bin /sdcard/Android/data/com.theadidev.xync/files/big.bin
 * adb shell am start -n com.theadidev.xync/.debug.DebugSendActivity --es name big.bin
 */
class DebugSendActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val src = File(getExternalFilesDir(null), intent.getStringExtra("name") ?: "test.bin")
        thread {
            val copy = File(File(cacheDir, "outgoing").apply { mkdirs() }, "debug-" + System.nanoTime())
            src.copyTo(copy)
            graph.files.send(CachedSource(copy, src.name, "application/octet-stream"))
            runOnUiThread { finish() }
        }
    }
}
