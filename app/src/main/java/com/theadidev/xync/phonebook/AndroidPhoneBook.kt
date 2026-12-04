package com.theadidev.xync.phonebook

import android.Manifest
import android.content.Context
import android.content.ContentUris
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.provider.CallLog
import android.provider.ContactsContract
import java.io.ByteArrayOutputStream
import android.provider.ContactsContract.CommonDataKinds.Phone
import com.theadidev.xync.protocol.CallLogEntry
import com.theadidev.xync.protocol.Contact
import com.theadidev.xync.protocol.ContactNumber
import com.theadidev.xync.sms.ContactNames
import com.theadidev.xync.sms.has

/** Call log (CallLog.Calls) and contacts (ContactsContract phone rows). */
class AndroidPhoneBook(
    private val ctx: Context,
    private val names: ContactNames,
    private val clearMissedCallNotifications: () -> Unit = {},
) : PhoneBookSource {
    private val cr = ctx.contentResolver

    override fun callLog(limit: Int, before: Long?): Pair<List<CallLogEntry>, Boolean> {
        if (!ctx.has(Manifest.permission.READ_CALL_LOG)) return emptyList<CallLogEntry>() to false
        val out = ArrayList<CallLogEntry>()
        var more = false
        cr.query(
            CallLog.Calls.CONTENT_URI,
            arrayOf(CallLog.Calls._ID, CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.DATE,
                CallLog.Calls.DURATION, CallLog.Calls.TYPE, CallLog.Calls.NUMBER_PRESENTATION),
            before?.let { "${CallLog.Calls.DATE} < ?" }, before?.let { arrayOf(it.toString()) }, "${CallLog.Calls.DATE} DESC",
        )?.use { c ->
            while (c.moveToNext()) {
                if (out.size == limit) { more = true; break }
                val number = c.getString(1)?.takeIf { it.isNotBlank() && c.getInt(6) == CallLog.Calls.PRESENTATION_ALLOWED }
                out += CallLogEntry(
                    callId = c.getString(0),
                    number = number,
                    contactName = c.getString(2)?.takeIf { it.isNotBlank() } ?: names.lookup(number),
                    date = c.getLong(3),
                    durationSec = c.getLong(4).coerceIn(0, Int.MAX_VALUE.toLong()).toInt(),
                    kind = kind(c.getInt(5)),
                )
            }
        }
        return out to more
    }

    /** PROTOCOL.md §6.7 calls.read. */
    override fun markCallsRead(upTo: Long): String? {
        if (!ctx.has(Manifest.permission.READ_CALL_LOG) || !ctx.has(Manifest.permission.WRITE_CALL_LOG)) return "permission_denied"
        val unseen = "${CallLog.Calls.TYPE} = ${CallLog.Calls.MISSED_TYPE} AND (${CallLog.Calls.NEW} = 1 OR ${CallLog.Calls.IS_READ} = 0)"
        cr.update(
            CallLog.Calls.CONTENT_URI,
            ContentValues().apply { put(CallLog.Calls.NEW, 0); put(CallLog.Calls.IS_READ, 1) },
            "$unseen AND ${CallLog.Calls.DATE} <= ?", arrayOf(upTo.toString()),
        )
        val newer = cr.query(CallLog.Calls.CONTENT_URI, arrayOf(CallLog.Calls._ID), unseen, null, null)?.use { it.count } ?: 0
        if (newer == 0) clearMissedCallNotifications() // a newer missed call keeps its notification
        return null
    }

    override fun contacts(limit: Int, offset: Int): Pair<List<Contact>, Boolean> {
        if (!ctx.has(Manifest.permission.READ_CONTACTS)) return emptyList<Contact>() to false
        val all = LinkedHashMap<String, Contact>()
        cr.query(
            Phone.CONTENT_URI,
            arrayOf(Phone.CONTACT_ID, Phone.DISPLAY_NAME_PRIMARY, Phone.NUMBER, Phone.TYPE, Phone.LABEL, Phone.STARRED, Phone.PHOTO_THUMBNAIL_URI),
            null, null, "${Phone.DISPLAY_NAME_PRIMARY} COLLATE LOCALIZED ASC, ${Phone.CONTACT_ID} ASC",
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0) ?: continue
                val number = c.getString(2)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val label = runCatching { Phone.getTypeLabel(ctx.resources, c.getInt(3), c.getString(4)).toString() }.getOrNull()
                val prev = all[id]
                if (prev == null) {
                    val name = c.getString(1)?.takeIf { it.isNotBlank() } ?: number
                    all[id] = Contact(id, name, listOf(ContactNumber(number, label)), c.getInt(5) != 0,
                        hasPhoto = if (c.isNull(6)) null else true)
                } else if (prev.numbers.none { digits(it.number) == digits(number) }) {
                    all[id] = prev.copy(numbers = prev.numbers + ContactNumber(number, label))
                }
            }
        }
        val list = all.values.toList()
        val page = list.drop(offset).take(limit)
        return page to (offset + page.size < list.size)
    }

    override fun photos(contactIds: List<String>, large: Boolean): Map<String, ByteArray> {
        if (!ctx.has(Manifest.permission.READ_CONTACTS)) return emptyMap()
        val max = if (large) 360 else 96
        val out = LinkedHashMap<String, ByteArray>()
        for (id in contactIds) {
            val contactId = id.toLongOrNull() ?: continue
            val uri = ContentUris.withAppendedId(ContactsContract.Contacts.CONTENT_URI, contactId)
            val bmp = runCatching {
                ContactsContract.Contacts.openContactPhotoInputStream(cr, uri, large)?.use { BitmapFactory.decodeStream(it) }
            }.getOrNull() ?: continue
            out[id] = squareJpeg(bmp, max)
        }
        return out
    }

    /** Center-crop to a square, scale down to [max] px, JPEG. */
    private fun squareJpeg(src: Bitmap, max: Int): ByteArray {
        val side = minOf(src.width, src.height)
        var b = Bitmap.createBitmap(src, (src.width - side) / 2, (src.height - side) / 2, side, side)
        if (side > max) b = Bitmap.createScaledBitmap(b, max, max, true)
        return ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
    }

    private fun digits(s: String) = s.filter(Char::isDigit).takeLast(10)

    private fun kind(type: Int) = when (type) {
        CallLog.Calls.OUTGOING_TYPE -> "outgoing"
        CallLog.Calls.MISSED_TYPE -> "missed"
        CallLog.Calls.REJECTED_TYPE -> "rejected"
        CallLog.Calls.BLOCKED_TYPE -> "blocked"
        CallLog.Calls.VOICEMAIL_TYPE -> "voicemail"
        else -> "incoming" // INCOMING, ANSWERED_EXTERNALLY
    }
}
