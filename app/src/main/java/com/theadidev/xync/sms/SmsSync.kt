package com.theadidev.xync.sms

import com.theadidev.xync.connection.Feature
import com.theadidev.xync.connection.FeatureResult
import com.theadidev.xync.protocol.Ack
import com.theadidev.xync.protocol.Msg
import com.theadidev.xync.protocol.SmsMessage
import com.theadidev.xync.protocol.SmsMessages
import com.theadidev.xync.protocol.SmsMessagesGet
import com.theadidev.xync.protocol.SmsRead
import com.theadidev.xync.protocol.SmsReceived
import com.theadidev.xync.protocol.SmsSend
import com.theadidev.xync.protocol.SmsThread
import com.theadidev.xync.protocol.SmsThreads
import com.theadidev.xync.protocol.SmsThreadsGet
import java.util.concurrent.Executor

/** The phone's SMS store (Android implementation: AndroidSms). Lists are newest first. */
interface SmsSource {
    fun threads(limit: Int, before: Long?): Pair<List<SmsThread>, Boolean>
    fun messages(threadId: String, limit: Int, before: Long?): Pair<List<SmsMessage>, Boolean>
    /** Send; [done] is called once with the radio's result (error: "failed" / "permission_denied"). */
    fun send(address: String, body: String, done: (ok: Boolean, error: String?) -> Unit)
    /** Mark a conversation's incoming messages up to [upTo] as read: null = done, else the ack error. Blocking. */
    fun markRead(threadId: String, upTo: Long): String? = "unsupported"
}

/**
 * SMS (PROTOCOL.md §6.6). Pure JVM: answers sms.threads.get / sms.messages.get, sends sms.send
 * with a deferred ack (after the radio result) and forwards incoming SMS.
 */
class SmsSync(
    private val send: (Msg) -> Boolean,
    private val worker: Executor,
    @Volatile var source: SmsSource? = null,
) : Feature {
    override fun onMessage(msg: Msg, payload: ByteArray): FeatureResult = when (msg) {
        is SmsThreadsGet -> {
            worker.execute {
                val (list, more) = runCatching { source?.threads(msg.limit.coerceIn(1, 100), msg.before) }.getOrNull() ?: (emptyList<SmsThread>() to false)
                send(SmsThreads(msg.id, list, more))
            }
            FeatureResult.Handled()
        }
        is SmsMessagesGet -> {
            worker.execute {
                val (list, more) = runCatching { source?.messages(msg.threadId, msg.limit.coerceIn(1, 100), msg.before) }.getOrNull()
                    ?: (emptyList<SmsMessage>() to false)
                send(SmsMessages(msg.id, msg.threadId, list, more))
            }
            FeatureResult.Handled()
        }
        is SmsSend -> {
            val src = source
            if (src == null || msg.address.isBlank() || msg.body.isEmpty()) {
                FeatureResult.Handled(Ack(msg.id, false, if (src == null) "permission_denied" else "failed"))
            } else {
                src.send(msg.address, msg.body) { ok, error -> send(Ack(msg.id, ok, if (ok) null else error ?: "failed")) }
                FeatureResult.Deferred
            }
        }
        is SmsRead -> {
            worker.execute {
                val src = source
                val error = if (src == null) "permission_denied" else runCatching { src.markRead(msg.threadId, msg.upTo) }.getOrDefault("failed")
                send(Ack(msg.id, error == null, error))
            }
            FeatureResult.Deferred
        }
        else -> FeatureResult.NotMine
    }

    /** A new incoming SMS was stored on the phone. */
    fun received(m: SmsMessage) {
        send(SmsReceived(m))
    }
}
