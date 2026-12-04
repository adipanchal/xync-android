package com.theadidev.xync.clipboard

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.theadidev.xync.graph

/** Share sheet target "Copy to Mac": puts shared text on the Mac's clipboard. */
class ShareTextActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = if (intent?.action == Intent.ACTION_SEND) {
            intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        } else null
        ClipboardReaderActivity.toast(this, graph.clipboard.sendLocal(text))
        finish()
    }
}
