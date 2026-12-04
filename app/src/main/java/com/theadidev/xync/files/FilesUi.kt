package com.theadidev.xync.files

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import com.theadidev.xync.R
import com.theadidev.xync.ui.MainActivity

/** Progress + "received" notifications for file transfers. */
object FileNotifications {
    private const val CHANNEL = "files"
    private const val PROGRESS_ID = 2

    private fun nm(ctx: Context): NotificationManager {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "File transfers", NotificationManager.IMPORTANCE_LOW))
        return nm
    }

    fun progress(ctx: Context, transfers: List<TransferInfo>) {
        val active = transfers.filter { !it.finished }
        val nm = nm(ctx)
        if (active.isEmpty()) { nm.cancel(PROGRESS_ID); return }
        val total = active.sumOf { it.size }.coerceAtLeast(1)
        val done = active.sumOf { it.transferred }
        val sending = active.count { it.outgoing }
        val receiving = active.size - sending
        val title = listOfNotNull(
            if (sending > 0) "Sending $sending file${if (sending > 1) "s" else ""} to Mac" else null,
            if (receiving > 0) "Receiving $receiving file${if (receiving > 1) "s" else ""}" else null,
        ).joinToString(" · ")
        val open = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        nm.notify(
            PROGRESS_ID,
            NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_xync)
                .setContentTitle(title)
                .setContentText(active.joinToString { it.name })
                .setProgress(1000, (done * 1000 / total).toInt(), false)
                .setOngoing(true).setSilent(true).setOnlyAlertOnce(true)
                .setContentIntent(open)
                .build(),
        )
    }

    fun finished(ctx: Context, t: TransferInfo) {
        val nm = nm(ctx)
        val (title, text) = when (t.state) {
            TransferInfo.State.DONE -> if (t.outgoing) "Sent to Mac" to t.name
                else "Received from Mac" to "${t.name} · ${t.location?.takeIf { it.startsWith("/") }?.let { java.io.File(it).parentFile?.name } ?: "Downloads/Xync"}"
            TransferInfo.State.CANCELLED -> "Transfer cancelled" to t.name
            else -> "Transfer failed" to "${t.name}: ${t.error ?: "error"}"
        }
        val intent = if (!t.outgoing && t.state == TransferInfo.State.DONE && t.location?.startsWith("content:") == true) {
            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(t.location), ctx.contentResolver.getType(Uri.parse(t.location)))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        } else Intent(ctx, MainActivity::class.java)
        nm.notify(
            t.fileId.hashCode(),
            NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_xync)
                .setContentTitle(title).setContentText(text)
                .setAutoCancel(true)
                .setContentIntent(PendingIntent.getActivity(ctx, t.fileId.hashCode(), intent, PendingIntent.FLAG_IMMUTABLE))
                .build(),
        )
    }
}
