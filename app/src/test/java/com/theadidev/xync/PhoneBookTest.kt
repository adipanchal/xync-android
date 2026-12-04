package com.theadidev.xync

import com.theadidev.xync.connection.FeatureResult
import com.theadidev.xync.phonebook.PhoneBookSource
import com.theadidev.xync.phonebook.PhoneBookSync
import com.theadidev.xync.protocol.Ack
import com.theadidev.xync.protocol.CallLogEntry
import com.theadidev.xync.protocol.CallsLog
import com.theadidev.xync.protocol.CallsLogGet
import com.theadidev.xync.protocol.CallsRead
import com.theadidev.xync.protocol.Contact
import com.theadidev.xync.protocol.ContactNumber
import com.theadidev.xync.protocol.Contacts
import com.theadidev.xync.protocol.ContactsPhotos
import com.theadidev.xync.protocol.ContactsPhotosGet
import com.theadidev.xync.protocol.ContactsGet
import com.theadidev.xync.protocol.Msg
import com.theadidev.xync.protocol.SmsThreadsGet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneBookTest {
    private val sent = mutableListOf<Msg>()
    private val asked = mutableListOf<Pair<Int, Long?>>()
    private val source = object : PhoneBookSource {
        override fun callLog(limit: Int, before: Long?): Pair<List<CallLogEntry>, Boolean> {
            asked += limit to before
            return listOf(CallLogEntry("9", "+1555", "Alex", 1000, 65, "incoming")) to true
        }
        override fun contacts(limit: Int, offset: Int): Pair<List<Contact>, Boolean> {
            asked += limit to offset.toLong()
            return listOf(Contact("1", "Alex", listOf(ContactNumber("+1555", "Mobile")), true, hasPhoto = true)) to false
        }
        override fun markCallsRead(upTo: Long): String? = if (upTo == 5000L) null else "permission_denied"
        val photoAsks = mutableListOf<Pair<List<String>, Boolean>>()
        override fun photos(contactIds: List<String>, large: Boolean): Map<String, ByteArray> {
            photoAsks += contactIds to large
            return contactIds.filter { it != "none" }.associateWith { byteArrayOf(1, 2, 3) }
        }
    }
    private val sync = PhoneBookSync({ sent += it; true }, { it.run() }, source)

    @Test
    fun answersCallLogWithRefIdAndClampsLimit() {
        val req = CallsLogGet(limit = 1000, before = 5000)
        assertEquals(FeatureResult.Handled(), sync.onMessage(req, ByteArray(0)))
        val r = sent.single() as CallsLog
        assertEquals(req.id, r.refId); assertTrue(r.hasMore); assertEquals("incoming", r.calls[0].kind)
        assertEquals(100 to 5000L, asked.single())
    }

    @Test
    fun callsReadIsAcked() {
        assertEquals(FeatureResult.Deferred, sync.onMessage(CallsRead(5000), ByteArray(0)))
        assertTrue((sent.last() as Ack).ok)
        sync.onMessage(CallsRead(1), ByteArray(0))
        assertEquals("permission_denied", (sent.last() as Ack).error)
    }

    @Test
    fun answersContactsWithDefaultOffset() {
        val req = ContactsGet(limit = 9999)
        sync.onMessage(req, ByteArray(0))
        val r = sent.single() as Contacts
        assertEquals(req.id, r.refId); assertFalse(r.hasMore); assertEquals("Mobile", r.contacts[0].numbers[0].label)
        assertEquals(500 to 0L, asked.single())
    }

    @Test
    fun noSourceOrFailureAnswersEmpty() {
        val broken = PhoneBookSync({ sent += it; true }, { it.run() }, object : PhoneBookSource {
            override fun callLog(limit: Int, before: Long?): Pair<List<CallLogEntry>, Boolean> = error("db")
            override fun contacts(limit: Int, offset: Int): Pair<List<Contact>, Boolean> = error("db")
        })
        broken.onMessage(CallsLogGet(10), ByteArray(0))
        broken.onMessage(ContactsGet(10), ByteArray(0))
        PhoneBookSync({ sent += it; true }, { it.run() }).onMessage(ContactsGet(10), ByteArray(0))
        assertTrue((sent[0] as CallsLog).calls.isEmpty())
        assertTrue((sent[1] as Contacts).contacts.isEmpty())
        assertTrue((sent[2] as Contacts).contacts.isEmpty())
    }

    @Test
    fun answersPhotosBase64WithinLimits() {
        val req = ContactsPhotosGet((1..50).map { "$it" } + "none", "small")
        sync.onMessage(req, ByteArray(0))
        val r = sent.single() as ContactsPhotos
        assertEquals(req.id, r.refId); assertEquals("small", r.size)
        assertEquals(30, source.photoAsks.single().first.size) // ≤ 30 small
        assertEquals("AQID", r.photos[0].jpeg)
        sync.onMessage(ContactsPhotosGet(listOf("1", "2", "3", "4", "5", "6", "none"), "large"), ByteArray(0))
        assertEquals(5 to true, source.photoAsks.last().first.size to source.photoAsks.last().second) // ≤ 5 large
    }

    @Test
    fun ignoresOtherMessages() {
        assertEquals(FeatureResult.NotMine, sync.onMessage(SmsThreadsGet(10), ByteArray(0)))
    }
}
