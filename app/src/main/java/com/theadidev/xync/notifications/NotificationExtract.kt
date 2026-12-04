package com.theadidev.xync.notifications

import android.app.Notification
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import androidx.core.graphics.drawable.toBitmap
import com.theadidev.xync.crypto.b64
import com.theadidev.xync.protocol.NotificationData
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap

/** Turns a StatusBarNotification into protocol data, following the filter rules in PROTOCOL.md §6.4. */
class NotificationExtract(private val ctx: Context) {
    companion object {
        const val TEST_CHANNEL = "xync_test"
        private const val MAX_TITLE = 200
        private const val MAX_TEXT = 2000
        private const val ICON_PX = 96
        private const val MAX_ICON_BYTES = 24 * 1024
    }

    private val pm = ctx.packageManager
    private val labels = ConcurrentHashMap<String, String>()
    private val appIcons = ConcurrentHashMap<String, String>()

    fun toData(sbn: StatusBarNotification, ranking: NotificationListenerService.RankingMap?): NotificationData? {
        val n = sbn.notification
        if (sbn.packageName == ctx.packageName && n.channelId != TEST_CHANNEL) return null
        if (!sbn.isClearable) return null
        if (n.flags and (Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE or Notification.FLAG_GROUP_SUMMARY) != 0) return null
        if (n.category == Notification.CATEGORY_TRANSPORT || n.category == Notification.CATEGORY_SERVICE) return null
        if (ranking != null) {
            val r = NotificationListenerService.Ranking()
            if (ranking.getRanking(sbn.key, r) && r.importance in 1..NotificationManager.IMPORTANCE_MIN) return null
        }
        val (title, text) = titleAndText(n) ?: return null
        return NotificationData(
            key = sbn.key,
            packageName = sbn.packageName,
            appName = appName(sbn.packageName),
            title = title.take(MAX_TITLE),
            text = text.take(MAX_TEXT),
            canReply = replyAction(n) != null,
            postedAt = sbn.postTime,
        )
    }

    internal fun titleAndText(n: Notification): Pair<String, String>? {
        val e = n.extras
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)
        if (style != null && style.messages.isNotEmpty()) {
            // latest message from someone else (a null person = the user themself)
            val m = style.messages.lastOrNull { it.person != null && it.person?.isBot != true && it.person?.key != style.user.key }
                ?: style.messages.lastOrNull { it.person != null }
            if (m != null) {
                val sender = m.person?.name?.toString().orEmpty()
                val convo = style.conversationTitle?.toString()
                val group = style.isGroupConversation && convo != null
                val title = convo ?: sender.ifEmpty { e.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty() }
                val body = m.text?.toString().orEmpty()
                val text = if (group && sender.isNotEmpty()) "$sender: $body" else body
                if (title.isNotBlank() || text.isNotBlank()) return title to text
            }
        }
        val title = (e.getCharSequence(Notification.EXTRA_TITLE_BIG) ?: e.getCharSequence(Notification.EXTRA_TITLE))?.toString().orEmpty()
        val text = (e.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: e.getCharSequence(Notification.EXTRA_TEXT))?.toString()
            ?: e.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.joinToString("\n").orEmpty()
        if (title.isBlank() && text.isBlank()) return null
        return title.trim() to text.trim()
    }

    fun appName(pkg: String): String = labels.getOrPut(pkg) {
        try {
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (e: PackageManager.NameNotFoundException) {
            pkg
        }
    }

    /** The action to reply with: a free-form RemoteInput, preferring SEMANTIC_ACTION_REPLY. */
    fun replyAction(n: Notification): Notification.Action? {
        val candidates = n.actions.orEmpty().filter { a -> a.remoteInputs?.any { it.allowFreeFormInput } == true }
        return candidates.firstOrNull { it.semanticAction == Notification.Action.SEMANTIC_ACTION_REPLY } ?: candidates.firstOrNull()
    }

    /** "Mark as read": by its semantic action, else its English label. Never one that opens a screen. */
    fun markReadAction(n: Notification): Notification.Action? {
        val usable = n.actions.orEmpty().filter { it.actionIntent != null && (android.os.Build.VERSION.SDK_INT < 31 || !it.actionIntent.isActivity) }
        return usable.firstOrNull { it.semanticAction == Notification.Action.SEMANTIC_ACTION_MARK_AS_READ }
            ?: usable.firstOrNull { it.title?.toString()?.trim().equals("mark as read", ignoreCase = true) }
    }

    fun freeFormInputs(a: Notification.Action): Array<RemoteInput> = a.remoteInputs.orEmpty().filter { it.allowFreeFormInput }.toTypedArray()

    /** Large icon (e.g. the contact photo) or the app icon, as a ≤ 24 KiB PNG. */
    fun icon(sbn: StatusBarNotification): String? {
        val large = runCatching { sbn.notification.getLargeIcon()?.loadDrawable(ctx) }.getOrNull()
        if (large != null) encode(large)?.let { return it }
        return appIcon(sbn.packageName)
    }

    /** The app's own icon as a ≤ 24 KiB PNG. */
    fun appIcon(pkg: String): String? =
        appIcons[pkg] ?: runCatching { encode(pm.getApplicationIcon(pkg)) }.getOrNull()?.also { appIcons[pkg] = it }

    private fun encode(d: Drawable): String? {
        for (px in intArrayOf(ICON_PX, 64, 48)) {
            val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
            val src = d.toBitmap(px, px, Bitmap.Config.ARGB_8888)
            Canvas(bmp).drawBitmap(src, 0f, 0f, null)
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            if (out.size() <= MAX_ICON_BYTES) return b64(out.toByteArray())
        }
        return null
    }
}
