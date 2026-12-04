package com.theadidev.xync.clipboard

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.theadidev.xync.graph

/** Quick Settings tile "Send clipboard". */
class SendClipboardTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = if (graph.connection.isConnected) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            subtitle = if (graph.connection.isConnected) "to Mac" else "Mac offline"
            updateTile()
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        val i = ClipboardReaderActivity.intent(this, ClipboardReaderActivity.SOURCE_TILE)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        } else {
            @Suppress("DEPRECATION") startActivityAndCollapse(i)
        }
    }
}
