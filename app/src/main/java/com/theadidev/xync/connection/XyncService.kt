package com.theadidev.xync.connection

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.theadidev.xync.R
import com.theadidev.xync.XyncApp
import com.theadidev.xync.battery.BatteryMonitor
import com.theadidev.xync.files.FileNotifications
import com.theadidev.xync.graph
import com.theadidev.xync.ui.MainActivity
import com.theadidev.xync.ui.isUnrestricted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Keeps the connection to the Mac alive. Started from the app, the Quick Settings tile and on boot.
 *
 * Android lets an app run in the background only with a status notification (foreground service), or
 * while the system itself holds on to one of its services. It does that for the notification listener,
 * so with notification access and unrestricted battery the notification isn't needed ([keptAlive]);
 * the tile shows the connection instead. Without them the notification comes back.
 */
class XyncService : LifecycleService() {
    private lateinit var battery: BatteryMonitor
    private var foreground = false

    override fun onCreate() {
        super.onCreate()
        val conn = graph.connection
        conn.start()
        graph.startPermissionedWatchers()
        battery = BatteryMonitor(this) { level, charging -> conn.updateBattery(level, charging) }.also { it.start() }
        lifecycleScope.launch {
            graph.files.transfers.collect { FileNotifications.progress(this@XyncService, it) }
        }
        lifecycleScope.launch {
            combine(conn.status, conn.notice, graph.notifications.accessGranted) { _, _, _ -> }.collect { updateNotification() }
        }
    }

    private fun updateNotification() {
        if (keptAlive(this)) {
            if (foreground) ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            foreground = false
        } else if (foreground) {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
        } else goForeground()
    }

    private fun goForeground() {
        foreground = runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        }.onFailure { Log.w(TAG, "can't show the status notification: ${it.message}") }.isSuccess
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.getBooleanExtra(EXTRA_FOREGROUND, false) == true) goForeground() // Android insists after startForegroundService
        updateNotification()
        return START_STICKY
    }

    override fun onDestroy() {
        graph.smsObserver.stop()
        graph.phoneWatcher.stop()
        battery.stop()
        graph.connection.stop()
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val (title, text) = describe(graph.connection.status.value, graph.connection.notice.value)
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, XyncApp.CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_stat_xync)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED) // often gone again before it shows
            .setContentIntent(open)
            .build()
    }

    companion object {
        const val NOTIFICATION_ID = 1

        private const val TAG = "XyncService"
        private const val EXTRA_FOREGROUND = "foreground"

        /** Android keeps Xync running by itself (bound notification listener, no battery limits). */
        private fun keptAlive(ctx: Context) = ctx.graph.notifications.accessGranted.value && isUnrestricted(ctx)

        /** Start unless the user disconnected with the tile. False if Android doesn't allow it right now. */
        fun start(ctx: Context): Boolean {
            if (ctx.graph.settings.paused.value) return true
            val i = Intent(ctx, XyncService::class.java)
            if (keptAlive(ctx) && runCatching { ctx.startService(i) }.getOrNull() != null) return true
            return runCatching { ContextCompat.startForegroundService(ctx, i.putExtra(EXTRA_FOREGROUND, true)) }
                .onFailure { Log.w(TAG, "start: ${it.message}") }.isSuccess
        }

        /** Disconnect and stay off until [reconnect]. */
        fun disconnect(ctx: Context) {
            ctx.graph.settings.setPaused(true)
            ctx.stopService(Intent(ctx, XyncService::class.java))
        }

        /** Switch back on, or look for the Mac right now if already on. */
        fun reconnect(ctx: Context): Boolean {
            ctx.graph.settings.setPaused(false)
            return start(ctx).also { ctx.graph.connection.retry() }
        }

        fun describe(status: ConnStatus, notice: String?): Pair<String, String> = when (status) {
            is ConnStatus.Connected -> "Connected to ${status.macName}" to status.address
            is ConnStatus.Connecting -> "Connecting to ${status.macName}…" to status.address
            is ConnStatus.Searching -> "Looking for ${status.macName}…" to (notice ?: "Waiting for the Mac on this network")
            is ConnStatus.Pairing -> "Pairing with ${status.macName}" to (if (status.viaQr) "Checking the QR code" else "Code ${status.code}: confirm in the app")
            ConnStatus.NotPaired -> "Not paired" to "Open Xync to pair with your Mac"
            is ConnStatus.VersionMismatch -> "Update the other app" to "The Mac app uses a different protocol version"
            is ConnStatus.Rejected -> "Mac refused the connection" to status.message
            is ConnStatus.PausedByMac -> "Disconnected" to "Disconnected on ${status.macName}"
            ConnStatus.Stopped -> "Xync" to "Starting…"
        }
    }
}
