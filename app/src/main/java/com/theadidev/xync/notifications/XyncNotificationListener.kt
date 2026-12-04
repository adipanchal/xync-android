package com.theadidev.xync.notifications

import android.app.ActivityOptions
import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.telecom.TelecomManager
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import com.theadidev.xync.connection.XyncService
import com.theadidev.xync.graph
import com.theadidev.xync.protocol.NotificationData
import java.util.concurrent.Executors

/**
 * Reads the phone's notifications for the Mac, and replies/dismisses on the Mac's behalf.
 * Runs while "Notification access" is granted to Xync.
 */
class XyncNotificationListener : NotificationListenerService(), NotificationSource {
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var extract: NotificationExtract

    override fun onCreate() {
        super.onCreate()
        extract = NotificationExtract(this)
    }

    override fun onListenerConnected() {
        graph.notifications.source = this
        Log.i(TAG, "listener connected")
        if (graph.pairing.current != null) XyncService.start(this) // Android restarted the app: carry on
    }

    override fun onListenerDisconnected() {
        if (graph.notifications.source === this) graph.notifications.source = null
    }

    override fun onDestroy() {
        if (graph.notifications.source === this) graph.notifications.source = null
        worker.shutdown()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification, rankingMap: RankingMap?) {
        worker.execute {
            val data = runCatching { extract.toData(sbn, rankingMap) }.getOrNull() ?: return@execute
            graph.notifications.posted(data, runCatching { extract.icon(sbn) }.getOrNull())
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification, rankingMap: RankingMap?, reason: Int) {
        Log.i(TAG, "removed on phone: ${sbn.key} (reason $reason)")
        worker.execute { graph.notifications.removed(sbn.key) }
    }

    // ---------------------------------------------------------------- NotificationSource

    override fun active(): List<NotificationData> {
        val ranking = runCatching { currentRanking }.getOrNull()
        val list = runCatching { activeNotifications }.getOrNull().orEmpty().mapNotNull { extract.toData(it, ranking) }
        Log.i(TAG, "active for snapshot: ${list.size} (${list.joinToString { "${it.packageName}=${it.appName}" }})")
        return list
    }

    override fun icon(key: String): String? = find(key)?.let { extract.icon(it) }

    override fun reply(key: String, text: String): Outcome {
        val sbn = find(key) ?: return Outcome.NOT_FOUND
        val action = extract.replyAction(sbn.notification) ?: return Outcome.UNSUPPORTED
        val inputs = extract.freeFormInputs(action)
        val results = Bundle().apply { inputs.forEach { putCharSequence(it.resultKey, text) } }
        val intent = Intent().addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        RemoteInput.addResultsToIntent(inputs, intent, results)
        RemoteInput.setResultsSource(intent, RemoteInput.SOURCE_FREE_FORM_INPUT)
        return try {
            val options = if (Build.VERSION.SDK_INT >= 34) {
                ActivityOptions.makeBasic().setPendingIntentBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED,
                ).toBundle()
            } else null
            action.actionIntent.send(this, 0, intent, null, null, null, options)
            Log.i(TAG, "replied to $key")
            Outcome.OK
        } catch (e: PendingIntent.CanceledException) {
            Outcome.FAILED
        }
    }

    override fun dismiss(key: String): Outcome {
        Log.i(TAG, "Mac asked to dismiss $key (showing=${find(key) != null})")
        if (find(key) == null) return Outcome.NOT_FOUND
        cancelNotification(key)
        return Outcome.OK
    }

    override fun markConversationRead(c: Conversation): Outcome {
        val pkg = Telephony.Sms.getDefaultSmsPackage(this) ?: return Outcome.NOT_FOUND
        val shown = runCatching { activeNotifications }.getOrNull().orEmpty()
            .filter { it.packageName == pkg && it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0 }
            .filter { sbn -> extract.titleAndText(sbn.notification)?.let { (title, text) -> c.matches(title, text) } == true }
        if (shown.isEmpty()) return Outcome.NOT_FOUND
        var marked = false
        for (sbn in shown) {
            val action = extract.markReadAction(sbn.notification)
            if (action != null && runCatching { action.actionIntent.send() }.isSuccess) marked = true
            else if (sbn.isClearable) cancelNotification(sbn.key) // it was read on the Mac: at least stop showing it
        }
        Log.i(TAG, "conversation read on the Mac: ${shown.size} notification(s), mark-as-read=$marked")
        return if (marked) Outcome.OK else Outcome.UNSUPPORTED
    }

    override fun clearMissedCalls() {
        val phoneApps = setOfNotNull(getSystemService(TelecomManager::class.java)?.defaultDialerPackage, "com.android.server.telecom")
        val missed = runCatching { activeNotifications }.getOrNull().orEmpty()
            .filter { it.packageName in phoneApps && it.isClearable && it.notification.category == Notification.CATEGORY_MISSED_CALL }
        missed.forEach { cancelNotification(it.key) }
        Log.i(TAG, "missed calls seen on the Mac: ${missed.size} notification(s) cleared")
    }

    private fun find(key: String): StatusBarNotification? =
        runCatching { getActiveNotifications(arrayOf(key)) }.getOrNull()?.firstOrNull()

    companion object {
        private const val TAG = "XyncNotif"

        fun isEnabled(ctx: Context): Boolean = ctx.packageName in NotificationManagerCompat.getEnabledListenerPackages(ctx)

        fun settingsIntent(ctx: Context): List<Intent> = listOf(
            Intent("android.settings.NOTIFICATION_LISTENER_DETAIL_SETTINGS").putExtra(
                "android.provider.extra.NOTIFICATION_LISTENER_COMPONENT_NAME",
                ComponentName(ctx, XyncNotificationListener::class.java).flattenToString(),
            ),
            Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"),
        )
    }
}
