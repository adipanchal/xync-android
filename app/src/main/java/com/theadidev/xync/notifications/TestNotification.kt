package com.theadidev.xync.notifications

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import com.theadidev.xync.R

/**
 * "Send test notification": a conversation-style notification with a Reply action, so the whole
 * Mac → phone reply path can be tried without another app. Replies update the notification.
 */
object TestNotification {
    private const val ID = 4242
    private const val KEY_REPLY = "reply"

    private fun channel(ctx: Context): NotificationManager {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(NotificationExtract.TEST_CHANNEL, "Test notifications", NotificationManager.IMPORTANCE_DEFAULT),
        )
        return nm
    }

    fun post(ctx: Context, reply: String? = null) {
        val nm = channel(ctx)
        val me = Person.Builder().setName("You").setKey("me").build()
        val bot = Person.Builder().setName("Xync").setKey("xync").build()
        val style = NotificationCompat.MessagingStyle(me)
            .addMessage("Hi! Reply to me from your Mac 👋", System.currentTimeMillis() - 1000, bot)
        if (reply != null) style.addMessage(reply, System.currentTimeMillis(), null as Person?)
        val replyIntent = PendingIntent.getBroadcast(
            ctx, 0, Intent(ctx, TestReplyReceiver::class.java),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val action = NotificationCompat.Action.Builder(R.drawable.ic_stat_xync, "Reply", replyIntent)
            .addRemoteInput(RemoteInput.Builder(KEY_REPLY).setLabel("Reply").build())
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setAllowGeneratedReplies(false)
            .build()
        val n = NotificationCompat.Builder(ctx, NotificationExtract.TEST_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_xync)
            .setStyle(style)
            .addAction(action)
            .setAutoCancel(true)
            .setOnlyAlertOnce(reply != null)
            .build()
        nm.notify(ID, n)
    }

    class TestReplyReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_REPLY)?.toString() ?: return
            android.util.Log.i("XyncNotif", "test notification got reply: $text")
            post(context, text) // show the reply in the conversation (required for reply notifications)
        }
    }
}
