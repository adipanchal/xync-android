package com.theadidev.xync

import com.theadidev.xync.calls.CallControl
import com.theadidev.xync.calls.CallOutcome
import com.theadidev.xync.calls.CallsSync
import com.theadidev.xync.connection.FeatureResult
import com.theadidev.xync.protocol.Ack
import com.theadidev.xync.protocol.CallAction
import com.theadidev.xync.protocol.CallDial
import com.theadidev.xync.protocol.CallState
import com.theadidev.xync.protocol.DndView
import com.theadidev.xync.protocol.Msg
import com.theadidev.xync.protocol.SmsMessage
import com.theadidev.xync.protocol.SmsMessages
import com.theadidev.xync.protocol.SmsMessagesGet
import com.theadidev.xync.notifications.Conversation
import com.theadidev.xync.protocol.SmsRead
import com.theadidev.xync.protocol.SmsReceived
import com.theadidev.xync.protocol.SmsSend
import com.theadidev.xync.protocol.SmsThread
import com.theadidev.xync.protocol.SmsThreads
import com.theadidev.xync.protocol.SmsThreadsGet
import com.theadidev.xync.protocol.SyncSnapshot
import com.theadidev.xync.sms.SmsSource
import com.theadidev.xync.sms.SmsSync
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsTest {
    private val sent = mutableListOf<Msg>()
    private val msg = SmsMessage("1", "42", "+1555", "Alex", "hi", 1000, "inbox", false)
    private var sendDone: ((Boolean, String?) -> Unit)? = null
    private val source = object : SmsSource {
        val asked = mutableListOf<Triple<String?, Int, Long?>>()
        override fun threads(limit: Int, before: Long?): Pair<List<SmsThread>, Boolean> {
            asked += Triple(null, limit, before)
            return listOf(SmsThread("42", listOf("+1555"), "Alex", "hi", 1000, 1)) to true
        }
        override fun messages(threadId: String, limit: Int, before: Long?): Pair<List<SmsMessage>, Boolean> {
            asked += Triple(threadId, limit, before); return listOf(msg) to false
        }
        override fun send(address: String, body: String, done: (Boolean, String?) -> Unit) { sendDone = done }
        var readError: String? = null
        val read = mutableListOf<Pair<String, Long>>()
        override fun markRead(threadId: String, upTo: Long): String? { read += threadId to upTo; return readError }
    }
    private val sync = SmsSync({ sent += it; true }, { it.run() }, source)

    @Test
    fun answersRequestsWithRefIdAndClampsLimit() {
        val req = SmsThreadsGet(limit = 500)
        assertEquals(FeatureResult.Handled(), sync.onMessage(req, ByteArray(0)))
        val r = sent.single() as SmsThreads
        assertEquals(req.id, r.refId); assertTrue(r.hasMore); assertEquals("Alex", r.threads[0].contactName)
        assertEquals(100, source.asked[0].second)
        val mreq = SmsMessagesGet("42", 50, before = 2000)
        sync.onMessage(mreq, ByteArray(0))
        val m = sent.last() as SmsMessages
        assertEquals(mreq.id, m.refId); assertEquals("42", m.threadId); assertEquals(Triple("42", 50, 2000L), source.asked[1])
    }

    @Test
    fun sendIsAckedOnlyAfterTheRadioResult() {
        val s = SmsSend("+1555", "running late")
        assertEquals(FeatureResult.Deferred, sync.onMessage(s, ByteArray(0)))
        assertTrue(sent.isEmpty())
        sendDone!!(false, "failed")
        val ack = sent.single() as Ack
        assertEquals(s.id, ack.refId); assertFalse(ack.ok); assertEquals("failed", ack.error)
    }

    @Test
    fun withoutPermissionRequestsAreEmptyAndSendIsDenied() {
        val noPerm = SmsSync({ sent += it; true }, { it.run() }, null)
        noPerm.onMessage(SmsThreadsGet(limit = 10), ByteArray(0))
        assertTrue((sent.single() as SmsThreads).threads.isEmpty())
        val r = noPerm.onMessage(SmsSend("+1", "x"), ByteArray(0)) as FeatureResult.Handled
        assertEquals("permission_denied", r.ack!!.error)
    }

    @Test
    fun readIsAckedWithTheStoresResult() {
        assertEquals(FeatureResult.Deferred, sync.onMessage(SmsRead("42", 1000), ByteArray(0)))
        assertTrue((sent.last() as Ack).ok)
        source.readError = "unsupported"
        val r = SmsRead("42", 2000)
        sync.onMessage(r, ByteArray(0))
        val ack = sent.last() as Ack
        assertEquals(r.id, ack.refId); assertFalse(ack.ok); assertEquals("unsupported", ack.error)
        assertEquals(listOf("42" to 1000L, "42" to 2000L), source.read)
    }

    @Test
    fun onlyTheConversationsOwnNotificationMatches() {
        val alex = Conversation("+919876543210", "Alex", listOf("On my way"))
        assertTrue(alex.matches("Alex", "On my way"))
        assertFalse(alex.matches("Alex", "Something else"))   // another Alex
        assertFalse(alex.matches("Alexa", "On my way"))
        assertTrue(alex.matches("098765 43210", ""))          // same number, other format
        assertFalse(alex.matches("+91 98765 43211", "On my way"))
        val bank = Conversation("JX-SBIUPI-S", null, listOf("debited"))
        assertTrue(bank.matches("JX-SBIUPI-S", ""))
        assertFalse(bank.matches("AX-SBIUPI-S", "debited"))
        assertFalse(bank.matches("", "debited"))
        assertFalse(Conversation("", null, listOf("x")).matches("12345", "x"))
    }

    @Test
    fun incomingIsForwarded() {
        sync.received(msg)
        assertEquals(msg, (sent.single() as SmsReceived).message)
    }
}

class CallsTest {
    private val sent = mutableListOf<Msg>()
    private val did = mutableListOf<String>()
    private val control = object : CallControl {
        override fun answer(): CallOutcome { did += "answer"; return CallOutcome.OK }
        override fun hangUp(): CallOutcome { did += "hangUp"; return CallOutcome.OK }
        override fun dial(number: String): CallOutcome { did += "dial $number"; return CallOutcome.OK }
        var mic = false
        override fun setMuted(muted: Boolean): CallOutcome { did += if (muted) "mute" else "unmute"; mic = muted; return CallOutcome.OK }
        override fun isMuted() = mic
    }
    private val calls = CallsSync({ sent += it; true }, control)
    private fun ack(m: Msg) = (calls.onMessage(m, ByteArray(0)) as FeatureResult.Handled).ack!!

    @Test
    fun incomingCallLifecycle() {
        calls.stateChanged("ringing", "+1555", "Alex")
        calls.stateChanged("ringing", null, null)              // duplicate broadcast without number: no repeat
        assertEquals("ringing", calls.contribute(SyncSnapshot(emptyList(), DndView(false))).call?.state)
        assertTrue(ack(CallAction("answer")).ok)
        calls.stateChanged("active", null, null)
        calls.stateChanged("ended", null, null)
        calls.stateChanged("ended", null, null)                // idle again: nothing
        assertEquals(listOf("ringing", "active", "ended"), sent.map { (it as CallState).state })
        assertEquals(listOf("+1555", "+1555", "+1555"), sent.map { (it as CallState).number })
        assertNull(calls.contribute(SyncSnapshot(emptyList(), DndView(false))).call)
        assertEquals(listOf("answer"), did)
    }

    @Test
    fun actionsNeedAMatchingCall() {
        assertEquals("not_found", ack(CallAction("answer")).error)
        assertEquals("not_found", ack(CallAction("end")).error)
        calls.stateChanged("ringing", "+1", null)
        assertTrue(ack(CallAction("decline")).ok)
        assertEquals(listOf("hangUp"), did)
    }

    @Test
    fun dialedNumberLabelsTheOutgoingCall() {
        assertTrue(ack(CallDial("+1999")).ok)
        calls.stateChanged("active", null, null)
        assertEquals("+1999", (sent.single() as CallState).number)
        assertEquals(listOf("dial +1999"), did)
    }

    @Test
    fun muteDuringACall() {
        assertEquals("not_found", ack(CallAction("mute")).error)          // no call
        calls.stateChanged("ringing", "+1", null)
        assertEquals("not_found", ack(CallAction("mute")).error)          // not answered yet
        calls.stateChanged("active", null, null)
        assertTrue(ack(CallAction("mute")).ok)
        assertEquals(true, (sent.last() as CallState).muted)
        assertEquals(true, calls.contribute(SyncSnapshot(emptyList(), DndView(false))).call?.muted)
        calls.mutedChanged(true)                                        // the broadcast for our own change: no repeat
        calls.mutedChanged(false)                                       // unmuted on the phone
        assertNull((sent.last() as CallState).muted)
        assertTrue(ack(CallAction("mute")).ok)
        calls.stateChanged("ended", null, null)                         // muted for the Mac: unmuted again
        assertEquals(listOf("mute", "mute", "unmute"), did)
        assertEquals(listOf(null, null, true, null, true, null), sent.map { (it as CallState).muted })
    }

    @Test
    fun aCallStartsWithTheMicrophonesState() {
        control.mic = true                                              // muted before the call (by someone else)
        calls.stateChanged("active", "+1", null)
        assertEquals(true, (sent.single() as CallState).muted)
        calls.stateChanged("ended", null, null)
        assertEquals(emptyList<String>(), did)                          // not ours: left alone
    }

    @Test
    fun noControlMeansPermissionDenied() {
        val c = CallsSync({ true }, null)
        assertEquals("permission_denied", (c.onMessage(CallDial("+1"), ByteArray(0)) as FeatureResult.Handled).ack!!.error)
    }
}
