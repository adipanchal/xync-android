package com.theadidev.xync

import com.theadidev.xync.connection.FeatureResult
import com.theadidev.xync.notifications.AppSource
import com.theadidev.xync.notifications.NotificationSource
import com.theadidev.xync.notifications.NotificationsSync
import com.theadidev.xync.notifications.Outcome
import com.theadidev.xync.protocol.Ack
import com.theadidev.xync.protocol.DndView
import com.theadidev.xync.protocol.Msg
import com.theadidev.xync.protocol.NotifApps
import com.theadidev.xync.protocol.NotifAppsGet
import com.theadidev.xync.protocol.NotifDismiss
import com.theadidev.xync.protocol.NotifPosted
import com.theadidev.xync.protocol.NotifRemoved
import com.theadidev.xync.protocol.NotifReply
import com.theadidev.xync.protocol.NotificationData
import com.theadidev.xync.protocol.SyncSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationsTest {
    private val sent = mutableListOf<Msg>()
    private var resnapshots = 0
    private val sync = NotificationsSync(send = { sent += it; true }, resnapshot = { resnapshots++ })
    private fun n(key: String, text: String = "hi", canReply: Boolean = true) =
        NotificationData(key, "com.whatsapp", "WhatsApp", "Mom", text, canReply, 1000)

    private inner class FakeSource : NotificationSource {
        val showing = linkedMapOf("k1" to n("k1"), "k2" to n("k2", canReply = false))
        val replies = mutableListOf<Pair<String, String>>()
        override fun active() = showing.values.toList()
        override fun icon(key: String) = if (key == "k1") "iVBORw0KGgo=" else null
        override fun reply(key: String, text: String): Outcome {
            val item = showing[key] ?: return Outcome.NOT_FOUND
            if (!item.canReply) return Outcome.UNSUPPORTED
            replies += key to text; return Outcome.OK
        }
        override fun dismiss(key: String) = if (showing.remove(key) != null) Outcome.OK else Outcome.NOT_FOUND
    }

    private fun ack(msg: Msg): Ack = (sync.onMessage(msg, ByteArray(0)) as FeatureResult.Handled).ack!!

    @Test
    fun forwardsOnlyChangedContentAndRemovalsOfForwardedOnes() {
        sync.posted(n("a"), "icon")
        sync.posted(n("a"), "icon")                  // same content: not sent again
        sync.posted(n("a", text = "new message"), null)
        sync.removed("a")
        sync.removed("never-forwarded")
        assertEquals(listOf("notif.posted", "notif.posted", "notif.removed"), sent.map { it::class.simpleName!!.let(::wire) })
        assertEquals("icon", (sent[0] as NotifPosted).iconPng)
        assertEquals("new message", (sent[1] as NotifPosted).text)
    }

    @Test
    fun snapshotListsActiveWithoutIconsThenIconsFollow() {
        sync.source = FakeSource()
        val snap = sync.contribute(SyncSnapshot(emptyList(), DndView(false)))
        assertEquals(listOf("k1", "k2"), snap.notifications.map { it.key })
        assertTrue(snap.notifications.all { it.iconPng == null })
        sync.onPeerSnapshot(SyncSnapshot(emptyList(), DndView(false)))
        val posted = sent.single() as NotifPosted                 // only k1 has an icon
        assertEquals("k1", posted.key); assertEquals("iVBORw0KGgo=", posted.iconPng)
        sent.clear()
        sync.posted(n("k1"), null)                                // already in the snapshot: no repeat
        assertTrue(sent.isEmpty())
    }

    @Test
    fun replyAndDismissAcks() {
        assertEquals(Ack("x", false, "permission_denied").copy(id = "", ts = 0), ack(NotifReply("k1", "yo", id = "x")).copy(id = "", ts = 0))
        val src = FakeSource()
        sync.source = src
        sync.contribute(SyncSnapshot(emptyList(), DndView(false)))
        assertTrue(ack(NotifReply("k1", "on my way")).ok)
        assertEquals(listOf("k1" to "on my way"), src.replies)
        assertEquals("unsupported", ack(NotifReply("k2", "x")).error)
        assertEquals("not_found", ack(NotifReply("gone", "x")).error)
        sent.clear()
        assertTrue(ack(NotifDismiss("k1")).ok)
        assertEquals("k1", (sent.single() as NotifRemoved).key)  // Mac learns it's gone
        assertTrue("already gone counts as dismissed", ack(NotifDismiss("k1")).ok)
    }

    @Test
    fun grantingAccessMidSessionAsksForAFreshSnapshot() {
        sync.source = FakeSource()
        sync.source = FakeSource()   // already connected: no second request
        assertEquals(1, resnapshots)
        sync.source = null
        sync.source = FakeSource()
        assertEquals(2, resnapshots)
    }

    @Test
    fun appListIsPagedWithIconsAndWithoutASourceIsEmpty() {
        val apps = object : AppSource {
            var lists = 0
            override fun list() = (1..30).map { "app.$it" to "App $it" }.also { lists++ }
            override fun icon(packageName: String) = if (packageName == "app.2") error("broken icon") else "icon of $packageName"
        }
        val s = NotificationsSync({ sent += it; true }, apps = apps)
        s.onMessage(NotifAppsGet(limit = 500, id = "a"), ByteArray(0))
        s.onMessage(NotifAppsGet(limit = 24, offset = 24, id = "b"), ByteArray(0))
        s.onMessage(NotifAppsGet(limit = 24, offset = 99, id = "c"), ByteArray(0))
        val (first, second, past) = sent.map { it as NotifApps }
        assertEquals("a", first.refId)
        assertEquals(24, first.apps.size) // capped: the icons must fit a frame
        assertTrue(first.hasMore)
        assertEquals("icon of app.1", first.apps[0].iconPng)
        assertEquals(null, first.apps[1].iconPng)
        assertEquals((25..30).map { "App $it" }, second.apps.map { it.name })
        assertEquals(false, second.hasMore)
        assertTrue(past.apps.isEmpty() && !past.hasMore)
        assertEquals("pages come from one list", 1, apps.lists)

        sent.clear()
        sync.onMessage(NotifAppsGet(limit = 24), ByteArray(0))
        assertTrue((sent.single() as NotifApps).apps.isEmpty())
    }

    private fun wire(cls: String) = when (cls) {
        "NotifPosted" -> "notif.posted"; "NotifRemoved" -> "notif.removed"; else -> cls
    }
}
