package com.theadidev.xync

import com.theadidev.xync.clipboard.ClipboardIO
import com.theadidev.xync.clipboard.ClipboardSync
import com.theadidev.xync.clipboard.ClipboardSync.SendResult
import com.theadidev.xync.protocol.ClipboardMsg
import com.theadidev.xync.protocol.ClipboardView
import com.theadidev.xync.protocol.DndView
import com.theadidev.xync.protocol.Msg
import com.theadidev.xync.protocol.SyncSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardTest {
    private val me = "11111111-1111-4111-8111-111111111111"
    private val mac = "22222222-2222-4222-8222-222222222222"
    private val written = mutableListOf<String>()
    private val sent = mutableListOf<Msg>()
    private var online = true
    private var now = 1_000L
    private val sync = ClipboardSync(me, object : ClipboardIO { override fun write(text: String) { written += text } }, null,
        send = { sent += it; online }, clock = { now })

    private fun fromMac(text: String, ts: Long = now) = ClipboardMsg(text, ClipboardSync.hashOf(text), mac, ts = ts)

    @Test
    fun sendsLocalCopyWithHashAndOrigin() {
        assertEquals(SendResult.SENT, sync.sendLocal("hello"))
        val m = sent.single() as ClipboardMsg
        assertEquals("hello", m.text)
        assertEquals(me, m.origin)
        assertEquals("2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824", m.hash)
    }

    @Test
    fun appliesMacClipboardAndDoesNotEchoIt() {
        sync.onMessage(fromMac("from mac"), ByteArray(0))
        assertEquals(listOf("from mac"), written)
        // Our own write triggers a "local copy" (foreground listener / Copy tap): must not go back.
        assertEquals(SendResult.DUPLICATE, sync.sendLocal("from mac"))
        assertTrue(sent.isEmpty())
        // the same text again from the Mac is ignored
        sync.onMessage(fromMac("from mac"), ByteArray(0))
        assertEquals(1, written.size)
    }

    @Test
    fun recopyingOldMacTextAfterNewLocalCopyIsSent() {
        sync.onMessage(fromMac("X"), ByteArray(0))
        sync.sendLocal("Y")
        assertEquals(SendResult.SENT, sync.sendLocal("X"))
        assertEquals(listOf("Y", "X"), sent.map { (it as ClipboardMsg).text })
    }

    @Test
    fun ignoresBadHashOwnOriginTooLargeAndDisabled() {
        sync.onMessage(ClipboardMsg("a", "00".repeat(32), mac), ByteArray(0))
        sync.onMessage(ClipboardMsg("b", ClipboardSync.hashOf("b"), me), ByteArray(0))
        assertTrue(written.isEmpty())
        assertEquals(SendResult.TOO_LARGE, sync.sendLocal("x".repeat(ClipboardSync.MAX_BYTES + 1)))
        assertEquals(SendResult.EMPTY, sync.sendLocal(""))
        sync.setEnabled(false)
        assertEquals(SendResult.DISABLED, sync.sendLocal("z"))
        sync.onMessage(fromMac("c"), ByteArray(0))
        assertTrue(written.isEmpty())
    }

    @Test
    fun snapshotCarriesHashAndTs() {
        assertNull(sync.contribute(SyncSnapshot(emptyList(), DndView(false))).clipboard)
        sync.sendLocal("hi")
        assertEquals(ClipboardView(ClipboardSync.hashOf("hi"), 1_000L), sync.contribute(SyncSnapshot(emptyList(), DndView(false))).clipboard)
    }

    @Test
    fun catchUpSendsOnlyWhenPhoneIsNewer() {
        online = false
        now = 5_000
        assertEquals(SendResult.OFFLINE, sync.sendLocal("copied offline"))
        sent.clear(); online = true
        // Mac's clipboard is older -> phone sends its copy, keeping the original ts
        sync.onPeerSnapshot(SyncSnapshot(emptyList(), DndView(false), clipboard = ClipboardView("ab".repeat(32), 4_000)))
        val m = sent.single() as ClipboardMsg
        assertEquals("copied offline", m.text); assertEquals(5_000L, m.ts)
        sent.clear()
        // Mac newer, or equal ts (Mac wins ties), or same hash -> nothing
        sync.onPeerSnapshot(SyncSnapshot(emptyList(), DndView(false), clipboard = ClipboardView("ab".repeat(32), 6_000)))
        sync.onPeerSnapshot(SyncSnapshot(emptyList(), DndView(false), clipboard = ClipboardView("ab".repeat(32), 5_000)))
        sync.onPeerSnapshot(SyncSnapshot(emptyList(), DndView(false), clipboard = ClipboardView(ClipboardSync.hashOf("copied offline"), 1)))
        assertTrue(sent.isEmpty())
    }
}
