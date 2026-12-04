package com.theadidev.xync.sms

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.provider.ContactsContract
import android.provider.Telephony
import android.telephony.SmsManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.theadidev.xync.notifications.Conversation
import com.theadidev.xync.notifications.Outcome
import com.theadidev.xync.protocol.SmsMessage
import com.theadidev.xync.protocol.SmsThread
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "XyncSms"

fun Context.has(permission: String) = ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

/** Contact names for phone numbers (cached; null without READ_CONTACTS or no match). */
class ContactNames(private val ctx: Context) {
    private val cache = ConcurrentHashMap<String, String>()
    private val misses = ConcurrentHashMap.newKeySet<String>()

    fun lookup(number: String?): String? {
        if (number.isNullOrBlank() || !ctx.has(Manifest.permission.READ_CONTACTS)) return null
        cache[number]?.let { return it }
        if (number in misses) return null
        val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
        val name = runCatching {
            ctx.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
        if (name != null) cache[number] = name else misses += number
        return name
    }
}

private fun box(type: Int) = when (type) {
    Telephony.Sms.MESSAGE_TYPE_INBOX -> "inbox"
    Telephony.Sms.MESSAGE_TYPE_SENT -> "sent"
    Telephony.Sms.MESSAGE_TYPE_OUTBOX -> "outbox"
    Telephony.Sms.MESSAGE_TYPE_FAILED -> "failed"
    Telephony.Sms.MESSAGE_TYPE_QUEUED -> "queued"
    else -> "draft"
}

/** SMS store access via the Telephony provider. */
class AndroidSms(
    private val ctx: Context,
    private val contacts: ContactNames,
    /** Presses "Mark as read" on the conversation's notification (NotificationSource). */
    private val markNotificationRead: (Conversation) -> Outcome = { Outcome.NOT_FOUND },
) : SmsSource {
    private val cr = ctx.contentResolver

    override fun threads(limit: Int, before: Long?): Pair<List<SmsThread>, Boolean> {
        if (!ctx.has(Manifest.permission.READ_SMS)) return emptyList<SmsThread>() to false
        val unread = HashMap<String, Int>()
        cr.query(Telephony.Sms.Inbox.CONTENT_URI, arrayOf(Telephony.Sms.THREAD_ID), "${Telephony.Sms.READ} = 0", null, null)?.use { c ->
            while (c.moveToNext()) c.getString(0)?.let { unread[it] = (unread[it] ?: 0) + 1 }
        }
        val out = LinkedHashMap<String, SmsThread>()
        var more = false
        cr.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf(Telephony.Sms.THREAD_ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE),
            before?.let { "${Telephony.Sms.DATE} < ?" }, before?.let { arrayOf(it.toString()) }, "${Telephony.Sms.DATE} DESC",
        )?.use { c ->
            while (c.moveToNext()) {
                val tid = c.getString(0) ?: continue
                if (tid in out) continue
                if (out.size == limit) { more = true; break }
                val address = c.getString(1).orEmpty()
                out[tid] = SmsThread(tid, listOf(address), contacts.lookup(address), c.getString(2).orEmpty().take(200), c.getLong(3), unread[tid] ?: 0)
            }
        }
        return out.values.toList() to more
    }

    override fun messages(threadId: String, limit: Int, before: Long?): Pair<List<SmsMessage>, Boolean> {
        if (!ctx.has(Manifest.permission.READ_SMS)) return emptyList<SmsMessage>() to false
        val sel = "${Telephony.Sms.THREAD_ID} = ?" + (before?.let { " AND ${Telephony.Sms.DATE} < ?" } ?: "")
        val args = listOfNotNull(threadId, before?.toString()).toTypedArray()
        val out = ArrayList<SmsMessage>()
        var more = false
        cr.query(Telephony.Sms.CONTENT_URI, PROJECTION, sel, args, "${Telephony.Sms.DATE} DESC")?.use { c ->
            while (c.moveToNext()) {
                if (out.size == limit) { more = true; break }
                out += row(c)
            }
        }
        return out to more
    }

    internal fun row(c: android.database.Cursor): SmsMessage {
        val address = c.getString(2).orEmpty()
        return SmsMessage(
            msgId = c.getString(0), threadId = c.getString(1), address = address, contactName = contacts.lookup(address),
            body = c.getString(3).orEmpty(), date = c.getLong(4), box = box(c.getInt(5)), read = c.getInt(6) != 0,
        )
    }

    override fun send(address: String, body: String, done: (Boolean, String?) -> Unit) {
        if (!ctx.has(Manifest.permission.SEND_SMS)) { done(false, "permission_denied"); return }
        val sms: SmsManager = if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(SmsManager::class.java) else @Suppress("DEPRECATION") SmsManager.getDefault()
        val parts = sms.divideMessage(body)
        val action = "com.theadidev.xync.SMS_SENT." + UUID.randomUUID()
        var remaining = parts.size
        var failed = false
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (resultCode != Activity.RESULT_OK) failed = true
                if (--remaining == 0) {
                    runCatching { ctx.unregisterReceiver(this) }
                    Log.i(TAG, "sms to …${address.takeLast(4)}: ${if (failed) "failed" else "sent"}")
                    done(!failed, if (failed) "failed" else null)
                }
            }
        }
        ContextCompat.registerReceiver(ctx, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        val intents = ArrayList(parts.indices.map { i ->
            PendingIntent.getBroadcast(ctx, i, Intent(action).setPackage(ctx.packageName), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
        })
        try {
            sms.sendMultipartTextMessage(address, null, parts, intents, null)
        } catch (e: Exception) {
            runCatching { ctx.unregisterReceiver(receiver) }
            Log.w(TAG, "send failed", e)
            done(false, "failed")
        }
    }

    private data class Unread(val address: String, val body: String, val date: Long)

    private fun unread(threadId: String): List<Unread> {
        val out = ArrayList<Unread>()
        cr.query(
            Telephony.Sms.Inbox.CONTENT_URI, arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE),
            "${Telephony.Sms.THREAD_ID} = ? AND ${Telephony.Sms.READ} = 0", arrayOf(threadId), "${Telephony.Sms.DATE} DESC",
        )?.use { c -> while (c.moveToNext()) out += Unread(c.getString(0).orEmpty(), c.getString(1).orEmpty(), c.getLong(2)) }
        return out
    }

    /** PROTOCOL.md §6.6 sms.read: the SMS store first (a no-op unless Xync may write it), then the notification. */
    override fun markRead(threadId: String, upTo: Long): String? {
        if (!ctx.has(Manifest.permission.READ_SMS)) return "permission_denied"
        fun left() = unread(threadId).any { it.date <= upTo }
        if (!left()) return null
        runCatching {
            cr.update(
                Telephony.Sms.CONTENT_URI,
                ContentValues().apply { put(Telephony.Sms.READ, 1); put(Telephony.Sms.SEEN, 1) },
                "${Telephony.Sms.THREAD_ID} = ? AND ${Telephony.Sms.READ} = 0 AND ${Telephony.Sms.TYPE} = ${Telephony.Sms.MESSAGE_TYPE_INBOX} AND ${Telephony.Sms.DATE} <= ?",
                arrayOf(threadId, upTo.toString()),
            )
        }
        val rest = unread(threadId)
        val stillUnread = rest.any { it.date <= upTo }
        // The notification stands for the whole conversation: leave it if something newer is unread.
        if (rest.any { it.date > upTo }) return if (stillUnread) "unsupported" else null
        val address = rest.firstOrNull()?.address ?: address(threadId) ?: return null
        val pressed = markNotificationRead(Conversation(address, contacts.lookup(address), rest.map { it.body }))
        if (stillUnread && pressed == Outcome.OK) { // the messaging app does it in its own time
            repeat(10) { if (!left()) return null; Thread.sleep(200) }
        }
        return if (left()) "unsupported" else null
    }

    private fun address(threadId: String): String? =
        cr.query(Telephony.Sms.Inbox.CONTENT_URI, arrayOf(Telephony.Sms.ADDRESS), "${Telephony.Sms.THREAD_ID} = ?", arrayOf(threadId), "${Telephony.Sms.DATE} DESC")
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }

    companion object {
        val PROJECTION = arrayOf(
            Telephony.Sms._ID, Telephony.Sms.THREAD_ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY,
            Telephony.Sms.DATE, Telephony.Sms.TYPE, Telephony.Sms.READ,
        )
    }
}

/** Watches the SMS provider and reports new incoming messages (PROTOCOL.md §6.6). */
class SmsObserver(private val ctx: Context, private val sms: AndroidSms, private val onIncoming: (SmsMessage) -> Unit) {
    private val prefs = ctx.getSharedPreferences("xync_sms", Context.MODE_PRIVATE)
    private val thread = HandlerThread("xync-sms").apply { start() }
    private val handler = Handler(thread.looper)
    private var observer: ContentObserver? = null

    @Synchronized
    fun start() {
        if (observer != null || !ctx.has(Manifest.permission.READ_SMS)) return
        if (!prefs.contains("lastId")) prefs.edit().putLong("lastId", maxInboxId()).apply() // don't replay old messages
        observer = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) = check()
        }.also { ctx.contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, it) }
        Log.i(TAG, "watching for incoming SMS")
    }

    fun stop() {
        observer?.let { ctx.contentResolver.unregisterContentObserver(it) }
        observer = null
    }

    private fun maxInboxId(): Long = runCatching {
        ctx.contentResolver.query(Telephony.Sms.Inbox.CONTENT_URI, arrayOf(Telephony.Sms._ID), null, null, "${Telephony.Sms._ID} DESC")?.use { c ->
            if (c.moveToFirst()) c.getLong(0) else 0L
        }
    }.getOrNull() ?: 0L

    private fun check() {
        val last = prefs.getLong("lastId", 0)
        var newest = last
        runCatching {
            ctx.contentResolver.query(Telephony.Sms.Inbox.CONTENT_URI, AndroidSms.PROJECTION, "${Telephony.Sms._ID} > ?", arrayOf(last.toString()), "${Telephony.Sms._ID} ASC")?.use { c ->
                while (c.moveToNext()) {
                    val m = sms.row(c)
                    newest = maxOf(newest, m.msgId.toLongOrNull() ?: newest)
                    onIncoming(m)
                }
            }
        }
        if (newest != last) prefs.edit().putLong("lastId", newest).apply()
    }
}
