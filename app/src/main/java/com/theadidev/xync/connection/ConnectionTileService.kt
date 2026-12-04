package com.theadidev.xync.connection

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.theadidev.xync.graph
import com.theadidev.xync.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** What the connection tile says and what a tap does. */
data class TileLook(val on: Boolean, val label: String, val subtitle: String, val tap: Tap) {
    enum class Tap { Disconnect, Reconnect, OpenApp }

    companion object {
        /** [macName]: the paired Mac, null when there is none. */
        fun of(status: ConnStatus, macName: String?): TileLook = when {
            status is ConnStatus.Connected -> TileLook(true, status.macName, "Connected", Tap.Disconnect)
            status is ConnStatus.Pairing -> TileLook(false, status.macName, "Pairing…", Tap.OpenApp)
            macName == null || status == ConnStatus.NotPaired -> TileLook(false, "Xync", "Connect a Mac", Tap.OpenApp)
            status is ConnStatus.VersionMismatch -> TileLook(false, macName, "Update needed", Tap.OpenApp)
            status is ConnStatus.Rejected -> TileLook(false, macName, "Pair again", Tap.OpenApp)
            status is ConnStatus.Connecting -> TileLook(false, "Reconnect", "Connecting…", Tap.Reconnect)
            else -> TileLook(false, "Reconnect", macName, Tap.Reconnect) // switched off, or the Mac isn't around
        }
    }
}

/** Quick Settings tile: shows whether the Mac is connected; a tap disconnects or reconnects. */
class ConnectionTileService : TileService() {
    private var scope: CoroutineScope? = null

    private fun look() = TileLook.of(graph.connection.status.value, graph.pairing.current?.name)

    override fun onStartListening() {
        super.onStartListening()
        scope?.cancel()
        scope = MainScope().also { s ->
            s.launch { graph.connection.status.combine(graph.pairing.paired) { _, _ -> look() }.collect(::show) }
        }
    }

    override fun onStopListening() {
        scope?.cancel(); scope = null
        super.onStopListening()
    }

    override fun onDestroy() {
        scope?.cancel(); scope = null
        super.onDestroy()
    }

    private fun show(look: TileLook) {
        qsTile?.apply {
            state = if (look.on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            label = look.label
            subtitle = look.subtitle
            updateTile()
        }
    }

    override fun onClick() {
        when (look().tap) {
            TileLook.Tap.Disconnect -> XyncService.disconnect(this)
            TileLook.Tap.Reconnect -> if (!XyncService.reconnect(this)) openApp()
            TileLook.Tap.OpenApp -> openApp()
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openApp() {
        val i = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        } else {
            @Suppress("DEPRECATION") startActivityAndCollapse(i)
        }
    }
}
