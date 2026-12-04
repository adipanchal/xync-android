package com.theadidev.xync.notifications

import com.theadidev.xync.connection.Feature
import com.theadidev.xync.connection.FeatureResult
import com.theadidev.xync.protocol.Ack
import com.theadidev.xync.protocol.Msg
import com.theadidev.xync.protocol.NotifApp
import com.theadidev.xync.protocol.NotifApps
import com.theadidev.xync.protocol.NotifAppsGet
import com.theadidev.xync.protocol.NotifDismiss
import com.theadidev.xync.protocol.NotifPosted
import com.theadidev.xync.protocol.NotifRemoved
import com.theadidev.xync.protocol.NotifReply
import com.theadidev.xync.protocol.NotificationData
import com.theadidev.xync.protocol.SyncSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

/** The apps on the phone (Android implementation: AndroidApps). Slow: called on a worker thread. */
interface AppSource {
    /** Package name and label of every app with a launcher icon, except Xync, sorted by label. */
    fun list(): List<Pair<String, String>>
    /** Base64 PNG of the app's own icon, or null. */
    fun icon(packageName: String): String?
}

/** What the notification listener provides (Android implementation: XyncNotificationListener). */
interface NotificationSource {
    /** Forwardable notifications currently showing (without icons). */
    fun active(): List<NotificationData>
    /** Base64 PNG for a notification's icon, or null. May be slow (called off the main thread). */
    fun icon(key: String): String?
    fun reply(key: String, text: String): Outcome
    fun dismiss(key: String): Outcome
    /** Press "Mark as read" on the messaging app's notification for this conversation (§6.6 sms.read). */
    fun markConversationRead(c: Conversation): Outcome = Outcome.NOT_FOUND
    /** Clear the phone app's missed-call notifications (§6.7 calls.read). */
    fun clearMissedCalls() {}
}

/** An SMS conversation, to find its notification: the notification's title is the contact name or the address. */
data class Conversation(val address: String, val contactName: String?, val unreadBodies: List<String>) {
    /**
     * An exact address is enough. A contact name isn't (two people can share one), so the text must
     * also be one of the conversation's unread messages. Never guess: a wrong match would hide someone's text.
     */
    fun matches(title: String, text: String): Boolean {
        val t = title.trim()
        if (t.isEmpty()) return false
        val digits = address.filter(Char::isDigit)
        if (t.equals(address.trim(), ignoreCase = true)) return true
        if (digits.length >= 10 && t.none(Char::isLetter) && t.filter(Char::isDigit).takeLast(10) == digits.takeLast(10)) return true
        return contactName != null && t.equals(contactName.trim(), ignoreCase = true) && text.isNotBlank() &&
            unreadBodies.any { it.trim() == text.trim() }
    }
}

enum class Outcome { OK, NOT_FOUND, UNSUPPORTED, FAILED }

/**
 * Notification sync (PROTOCOL.md §6.4). Pure JVM: forwards posted/removed notifications (only
 * when the content changed), fills the snapshot, re-sends icons after it, executes
 * notif.reply / notif.dismiss from the Mac and answers notif.apps.get.
 */
class NotificationsSync(
    private val send: (Msg) -> Boolean,
    /** Ask the connection to send a fresh sync.snapshot (§5.4) — used when access is granted mid-session. */
    private val resnapshot: () -> Unit = {},
    private val worker: Executor = Executor { it.run() },
    private val apps: AppSource? = null,
) : Feature {
    /** The list the pages of one notif.apps.get run come from. Only touched on [worker]. */
    private var appList: List<Pair<String, String>> = emptyList()

    @Volatile var source: NotificationSource? = null
        set(v) {
            val wasNull = field == null
            field = v
            _accessGranted.value = v != null
            if (wasNull && v != null) resnapshot()
        }

    private val _accessGranted = MutableStateFlow(false)
    /** The listener is connected (notification access is on). */
    val accessGranted: StateFlow<Boolean> = _accessGranted
    private val _forwarded = MutableStateFlow(0)
    val forwardedCount: StateFlow<Int> = _forwarded

    /** key -> signature of what the Mac last got for it. */
    private val sent = ConcurrentHashMap<String, String>()

    private fun sig(n: NotificationData) = "${n.title}\u0000${n.text}\u0000${n.canReply}"

    fun posted(n: NotificationData, iconPng: String?) {
        if (sent[n.key] == sig(n)) return
        sent[n.key] = sig(n)
        _forwarded.value = sent.size
        send(n.toPosted(iconPng))
    }

    fun removed(key: String) {
        if (sent.remove(key) != null) {
            _forwarded.value = sent.size
            send(NotifRemoved(key))
        }
    }

    override fun contribute(snapshot: SyncSnapshot): SyncSnapshot {
        val list = source?.active().orEmpty()
        sent.clear()
        list.forEach { sent[it.key] = sig(it) }
        _forwarded.value = sent.size
        return snapshot.copy(notifications = list)
    }

    /** After the snapshot exchange, deliver icons (notif.posted is an upsert, §5.4). */
    override fun onPeerSnapshot(snapshot: SyncSnapshot) {
        val src = source ?: return
        for (n in src.active()) {
            val icon = runCatching { src.icon(n.key) }.getOrNull() ?: continue
            send(n.toPosted(icon))
        }
    }

    override fun onMessage(msg: Msg, payload: ByteArray): FeatureResult = when (msg) {
        is NotifReply -> FeatureResult.Handled(run(msg.id) { it.reply(msg.key, msg.text) })
        is NotifDismiss -> FeatureResult.Handled(
            run(msg.id) { src -> src.dismiss(msg.key).let { if (it == Outcome.NOT_FOUND) Outcome.OK else it } }
                .also { if (it.ok) removed(msg.key) },
        )
        is NotifAppsGet -> {
            worker.execute {
                val offset = (msg.offset ?: 0).coerceAtLeast(0)
                if (offset == 0 || appList.isEmpty()) appList = runCatching { apps?.list() }.getOrNull().orEmpty()
                val page = appList.drop(offset).take(msg.limit.coerceIn(1, 24)) // §6.4 limit: the icons must fit a frame
                send(NotifApps(msg.id, page.map { (pkg, name) -> NotifApp(pkg, name, runCatching { apps?.icon(pkg) }.getOrNull()) },
                    hasMore = offset + page.size < appList.size && page.isNotEmpty()))
            }
            FeatureResult.Handled()
        }
        else -> FeatureResult.NotMine
    }

    private fun run(refId: String, action: (NotificationSource) -> Outcome): Ack {
        val src = source ?: return Ack(refId, ok = false, error = "permission_denied")
        return when (runCatching { action(src) }.getOrDefault(Outcome.FAILED)) {
            Outcome.OK -> Ack(refId, ok = true)
            Outcome.NOT_FOUND -> Ack(refId, ok = false, error = "not_found")
            Outcome.UNSUPPORTED -> Ack(refId, ok = false, error = "unsupported")
            Outcome.FAILED -> Ack(refId, ok = false, error = "failed")
        }
    }

    private fun NotificationData.toPosted(icon: String?) =
        NotifPosted(key, packageName, appName, title, text, canReply, postedAt, icon)
}
