package com.theadidev.xync.phonebook

import com.theadidev.xync.connection.Feature
import com.theadidev.xync.connection.FeatureResult
import com.theadidev.xync.protocol.Ack
import com.theadidev.xync.protocol.CallLogEntry
import com.theadidev.xync.protocol.CallsLog
import com.theadidev.xync.protocol.CallsLogGet
import com.theadidev.xync.protocol.CallsRead
import com.theadidev.xync.protocol.Contact
import com.theadidev.xync.protocol.ContactPhoto
import com.theadidev.xync.protocol.ContactsPhotos
import com.theadidev.xync.protocol.ContactsPhotosGet
import com.theadidev.xync.protocol.Contacts
import com.theadidev.xync.protocol.ContactsGet
import com.theadidev.xync.protocol.Msg
import java.util.Base64
import java.util.concurrent.Executor

/** The phone's call log and contacts (Android implementation: AndroidPhoneBook). Read-only, except for marking missed calls as seen. */
interface PhoneBookSource {
    /** Newest first; only entries strictly older than [before] when given. */
    fun callLog(limit: Int, before: Long?): Pair<List<CallLogEntry>, Boolean>
    /** Contacts with a phone number, sorted by name; [offset] contacts skipped. */
    fun contacts(limit: Int, offset: Int): Pair<List<Contact>, Boolean>
    /** Square JPEGs (≤ 96 px, or ≤ 360 px when [large]) by contact id; contacts without a photo are left out. */
    fun photos(contactIds: List<String>, large: Boolean): Map<String, ByteArray> = emptyMap()
    /** Mark missed calls up to [upTo] as seen: null = done, else the ack error. Blocking. */
    fun markCallsRead(upTo: Long): String? = "unsupported"
}

/**
 * Recent calls (PROTOCOL.md §6.7) and contacts (§6.10). Pure JVM: answers calls.log.get,
 * contacts.get and contacts.photos.get on a worker thread. A missing permission or a failed query answers an empty list.
 */
class PhoneBookSync(
    private val send: (Msg) -> Boolean,
    private val worker: Executor,
    @Volatile var source: PhoneBookSource? = null,
) : Feature {
    override fun onMessage(msg: Msg, payload: ByteArray): FeatureResult = when (msg) {
        is CallsLogGet -> {
            worker.execute {
                val (list, more) = runCatching { source?.callLog(msg.limit.coerceIn(1, 100), msg.before) }.getOrNull()
                    ?: (emptyList<CallLogEntry>() to false)
                send(CallsLog(msg.id, list, more))
            }
            FeatureResult.Handled()
        }
        is CallsRead -> {
            worker.execute {
                val src = source
                val error = if (src == null) "permission_denied" else runCatching { src.markCallsRead(msg.upTo) }.getOrDefault("failed")
                send(Ack(msg.id, error == null, error))
            }
            FeatureResult.Deferred
        }
        is ContactsGet -> {
            worker.execute {
                val (list, more) = runCatching { source?.contacts(msg.limit.coerceIn(1, 500), (msg.offset ?: 0).coerceAtLeast(0)) }.getOrNull()
                    ?: (emptyList<Contact>() to false)
                send(Contacts(msg.id, list, more))
            }
            FeatureResult.Handled()
        }
        is ContactsPhotosGet -> {
            val large = msg.size == "large"
            val ids = msg.contactIds.distinct().take(if (large) 5 else 30) // §6.10 limits keep the answer small
            worker.execute {
                val found = runCatching { source?.photos(ids, large) }.getOrNull().orEmpty()
                val enc = Base64.getEncoder()
                send(ContactsPhotos(msg.id, msg.size, found.map { (id, jpeg) -> ContactPhoto(id, enc.encodeToString(jpeg)) }))
            }
            FeatureResult.Handled()
        }
        else -> FeatureResult.NotMine
    }
}
