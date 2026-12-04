package com.theadidev.xync.sync

import com.theadidev.xync.protocol.Ack
import com.theadidev.xync.protocol.Msg
import com.theadidev.xync.protocol.Policies
import com.theadidev.xync.protocol.Wire
import com.theadidev.xync.protocol.nowMs

/**
 * Unacked actions waiting for an ack (PROTOCOL.md §5.2). Ordered; retried after reconnect with the
 * original id; removed when acked or when their TTL (measured from msg.ts) passes.
 */
class ActionQueue(private val clock: () -> Long = ::nowMs) {
    class Pending(val msg: Msg, val payload: ByteArray, val retry: Boolean, val ttlMs: Long?) {
        var sent = false
    }

    private val items = LinkedHashMap<String, Pending>()

    @Synchronized
    fun add(msg: Msg, payload: ByteArray = ByteArray(0)): Pending {
        val p = Policies.of(Wire.typeOf(msg))
        return Pending(msg, payload, p.queue, p.ttlMs).also { items[msg.id] = it }
    }

    @Synchronized
    fun ack(refId: String): Pending? = items.remove(refId)

    @Synchronized
    fun expired(): List<Pending> {
        val now = clock()
        val gone = items.values.filter { it.ttlMs != null && now - it.msg.ts > it.ttlMs }
        gone.forEach { items.remove(it.msg.id) }
        return gone
    }

    /** Actions to re-send after a reconnect, oldest first (expired ones are removed first). */
    @Synchronized
    fun forResend(): List<Pending> = items.values.filter { it.retry }

    /** On disconnect, actions that must not be retried fail immediately. */
    @Synchronized
    fun dropNonRetry(): List<Pending> {
        val gone = items.values.filter { !it.retry }
        gone.forEach { items.remove(it.msg.id) }
        return gone
    }

    @get:Synchronized
    val size: Int get() = items.size

}

/**
 * Receiver-side dedupe of the last [capacity] message ids (§5.3). For actions we keep the ack we
 * sent, so a duplicate gets the same ack again instead of being executed twice.
 */
class Dedupe(private val capacity: Int = 1000) {
    private val seen = object : LinkedHashMap<String, Ack?>(capacity + 1, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Ack?>?) = size > capacity
    }

    sealed class Result {
        object New : Result()
        class Duplicate(val ack: Ack?) : Result()
    }

    @Synchronized
    fun check(id: String): Result {
        if (seen.containsKey(id)) return Result.Duplicate(seen[id])
        seen[id] = null
        return Result.New
    }

    @Synchronized
    fun recordAck(id: String, ack: Ack) {
        seen[id] = ack
    }

    @get:Synchronized
    val size: Int get() = seen.size
}
