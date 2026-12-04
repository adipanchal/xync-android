package com.theadidev.xync.files

import com.theadidev.xync.connection.Feature
import com.theadidev.xync.connection.FeatureResult
import com.theadidev.xync.protocol.Ack
import com.theadidev.xync.protocol.FileAccept
import com.theadidev.xync.protocol.FileCancel
import com.theadidev.xync.protocol.FileChunk
import com.theadidev.xync.protocol.FileDone
import com.theadidev.xync.protocol.FileOffer
import com.theadidev.xync.protocol.FileReject
import com.theadidev.xync.protocol.Msg
import com.theadidev.xync.protocol.SyncSnapshot
import com.theadidev.xync.protocol.newId
import com.theadidev.xync.protocol.nowMs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.Executor

/** A file being sent (Android: a private copy of the shared file). */
interface OutgoingSource {
    val name: String
    val size: Long
    val mime: String
    fun read(offset: Long, len: Int): ByteArray
    fun sha256(): String
    /** Transfer finished (any outcome): release / delete the private copy. */
    fun close()
}

/** A file being received. Writes are strictly sequential. */
interface IncomingSink {
    /** Bytes really on disk (the resume offset). */
    val written: Long
    fun write(bytes: ByteArray)
    fun sha256(): String
    /** Make the file visible in its final place; returns where (e.g. a content URI). */
    fun finish(): String
    fun discard()
}

interface IncomingStore {
    /**
     * Open or resume the partial file for [fileId]. [destDir] (PROTOCOL.md §6.11) = save in that
     * shared-storage folder instead of Downloads/Xync; throws SecurityException without access.
     */
    fun open(fileId: String, name: String, size: Long, mime: String, destDir: String? = null): IncomingSink
}

/** How the engine talks to the connection. */
interface FileTransport {
    /** Queue an action (retried after reconnect within its TTL). Order not guaranteed. */
    fun queueAction(msg: Msg)
    /** Send now on the caller's thread, in call order. False when not connected. */
    fun sendNow(msg: Msg, payload: ByteArray = ByteArray(0), action: Boolean = false): Boolean
}

data class TransferInfo(
    val fileId: String,
    val name: String,
    val size: Long,
    val outgoing: Boolean,
    val transferred: Long,
    val state: State,
    val error: String? = null,
    /** Incoming + DONE: where the file is (content URI on Android). */
    val location: String? = null,
    /** Outgoing because the Mac pulled it from the file browser (no "sent" notification). */
    val pulled: Boolean = false,
) {
    enum class State { WAITING, ACTIVE, VERIFYING, DONE, FAILED, CANCELLED }
    val finished get() = state == State.DONE || state == State.FAILED || state == State.CANCELLED
    val progress: Float get() = if (size <= 0) (if (state == State.DONE) 1f else 0f) else (transferred.toFloat() / size).coerceIn(0f, 1f)
}

/**
 * File transfer engine (PROTOCOL.md §6.5), both directions: 256 KiB chunks, ≤ 32 unacked,
 * sha256 check, resume after reconnect from the receiver's real on-disk offset.
 * Pure JVM. All sends and disk work for outgoing files run on [worker] (single thread = ordered).
 */
class FileTransfers(
    private val transport: FileTransport,
    private val store: IncomingStore,
    private val worker: Executor,
    private val onFinished: (TransferInfo) -> Unit = {},
) : Feature {
    companion object {
        const val CHUNK = 256 * 1024
        const val WINDOW = 32 // PROTOCOL.md §6.5
        private const val KEEP_FINISHED = 20

        fun sanitize(name: String): String {
            val cleaned = name.filter { it >= ' ' && it != '/' && it != '\\' && it != ':' }.trim().trimStart('.').take(200)
            return cleaned.ifEmpty { "file" }
        }
    }

    private inner class Out(val fileId: String, val src: OutgoingSource, val pullId: String? = null, val relPath: String? = null) {
        var state = TransferInfo.State.WAITING
        var accepted = false
        var next = 0L
        var confirmed = 0L
        val inflight = LinkedHashMap<String, Long>() // chunk msg id -> end offset
        var doneSent = false
        var error: String? = null
        fun info() = TransferInfo(fileId, src.name, src.size, true, confirmed, state, error, pulled = pullId != null)
        fun offer() = FileOffer(fileId, src.name, src.size, src.mime, pullId = pullId, relPath = relPath)
    }

    private inner class In(val fileId: String, val name: String, val size: Long, var sink: IncomingSink?) {
        var state = TransferInfo.State.ACTIVE
        var error: String? = null
        var location: String? = null
        var transferred = sink?.written ?: 0L
        fun info() = TransferInfo(fileId, name, size, false, transferred, state, error, location)
    }

    private val lock = Any()
    private val outs = LinkedHashMap<String, Out>()
    private val ins = LinkedHashMap<String, In>()
    private val order = ArrayList<String>() // newest last
    private val _transfers = MutableStateFlow<List<TransferInfo>>(emptyList())
    val transfers: StateFlow<List<TransferInfo>> = _transfers
    @Volatile private var lastPublish = 0L

    // ---------------------------------------------------------------- outgoing

    /** Start sending a file to the Mac (for an fs.pull: [pullId] + [relPath], §6.11). Returns its fileId. */
    fun send(src: OutgoingSource, pullId: String? = null, relPath: String? = null): String {
        val o = Out(newId(), src, pullId, relPath)
        synchronized(lock) { outs[o.fileId] = o; order += o.fileId }
        publish(force = true)
        transport.queueAction(o.offer())
        return o.fileId
    }

    fun cancel(fileId: String) {
        val notify: TransferInfo?
        synchronized(lock) {
            val o = outs[fileId]
            val i = ins[fileId]
            notify = when {
                o != null && !o.info().finished -> { o.state = TransferInfo.State.CANCELLED; o.inflight.clear(); o.src.close(); o.info() }
                i != null && !i.info().finished -> { i.state = TransferInfo.State.CANCELLED; i.sink?.discard(); i.sink = null; i.info() }
                else -> null
            }
        }
        if (notify != null) {
            transport.queueAction(FileCancel(fileId, "user_cancelled"))
            publish(force = true)
            onFinished(notify)
        }
    }

    /** Fill the window with chunks; when all are acked, send file.done. Runs on the worker. */
    private fun pump(o: Out) = worker.execute {
        while (true) {
            val offset: Long
            val len: Int
            synchronized(lock) {
                if (o.state != TransferInfo.State.ACTIVE || !o.accepted) return@execute
                if (o.next >= o.src.size) {
                    if (o.inflight.isEmpty() && !o.doneSent) o.doneSent = true else return@execute
                    offset = -1; len = 0
                } else {
                    if (o.inflight.size >= WINDOW) return@execute
                    offset = o.next
                    len = minOf(CHUNK.toLong(), o.src.size - o.next).toInt()
                    o.next += len
                }
            }
            if (offset < 0) { // everything acked
                val hash = runCatching { o.src.sha256() }.getOrElse { fail(o, "can't read the file"); return@execute }
                transport.queueAction(FileDone(o.fileId, hash))
                synchronized(lock) { o.state = TransferInfo.State.VERIFYING }
                publish(force = true)
                return@execute
            }
            val bytes = runCatching { o.src.read(offset, len) }.getOrElse { fail(o, "can't read the file"); return@execute }
            val chunk = FileChunk(o.fileId, offset, bytes.size)
            synchronized(lock) { o.inflight[chunk.id] = offset + len }
            if (!transport.sendNow(chunk, bytes, action = true)) {
                synchronized(lock) { o.inflight.remove(chunk.id); o.next = minOf(o.next, offset) }
                return@execute // offline: resumes after reconnect
            }
        }
    }

    private fun fail(o: Out, why: String) {
        synchronized(lock) {
            if (o.info().finished) return
            o.state = TransferInfo.State.FAILED; o.error = why; o.inflight.clear()
        }
        o.src.close()
        publish(force = true)
        onFinished(o.info())
    }

    override fun onActionResult(msg: Msg, ok: Boolean, error: String?) {
        when (msg) {
            is FileChunk -> {
                val o = synchronized(lock) { outs[msg.fileId] } ?: return
                if (ok) {
                    synchronized(lock) {
                        o.inflight.remove(msg.id)?.let { end -> if (end > o.confirmed) o.confirmed = end }
                    }
                    publish()
                    pump(o)
                } else if (error == "bad_offset") {
                    // receiver lost track: resync with a fresh offer (§6.5)
                    synchronized(lock) { o.inflight.clear(); o.accepted = false }
                    transport.queueAction(o.offer())
                } else {
                    synchronized(lock) { o.inflight.clear() } // disconnected: wait for reconnect + re-offer
                }
            }
            is FileDone -> {
                val o = synchronized(lock) { outs[msg.fileId] } ?: return
                if (ok) {
                    synchronized(lock) { o.state = TransferInfo.State.DONE; o.confirmed = o.src.size }
                    o.src.close()
                    publish(force = true)
                    onFinished(o.info())
                } else if (error != "disconnected") {
                    fail(o, if (error == "sha256_mismatch") "file damaged in transit" else if (error == "expired") "Mac not reachable" else error ?: "failed")
                }
            }
            is FileOffer -> {
                val o = synchronized(lock) { outs[msg.fileId] } ?: return
                if (!ok && error == "expired" && !o.accepted) fail(o, "Mac not reachable")
            }
            else -> Unit
        }
    }

    /** New session: re-offer accepted, unfinished transfers so the receiver tells us where to resume. */
    override fun onPeerSnapshot(snapshot: SyncSnapshot) {
        val resume = synchronized(lock) {
            outs.values.filter { it.accepted && it.state == TransferInfo.State.ACTIVE && !it.doneSent }
                .onEach { it.inflight.clear(); it.accepted = false }
        }
        resume.forEach { transport.queueAction(it.offer()) }
    }

    // ---------------------------------------------------------------- messages from the Mac

    override fun onMessage(msg: Msg, payload: ByteArray): FeatureResult = when (msg) {
        is FileAccept -> FeatureResult.Handled(onAccept(msg))
        is FileReject -> FeatureResult.Handled(onReject(msg))
        is FileOffer -> FeatureResult.Handled(onOffer(msg))
        is FileChunk -> FeatureResult.Handled(onChunk(msg, payload))
        is FileDone -> onDone(msg)
        is FileCancel -> FeatureResult.Handled(onCancel(msg))
        else -> FeatureResult.NotMine
    }

    private fun onAccept(m: FileAccept): Ack {
        val o = synchronized(lock) { outs[m.fileId] } ?: return Ack(m.id, false, "not_found")
        synchronized(lock) {
            if (o.info().finished) return Ack(m.id, true)
            if (m.offset < 0 || m.offset > o.src.size) return Ack(m.id, false, "bad_offset")
            o.accepted = true
            o.state = TransferInfo.State.ACTIVE
            o.next = m.offset
            o.confirmed = m.offset
            o.inflight.clear()
            o.doneSent = false
        }
        publish(force = true)
        pump(o)
        return Ack(m.id, true)
    }

    private fun onReject(m: FileReject): Ack {
        synchronized(lock) { outs[m.fileId] }?.let { fail(it, "Mac declined" + (m.reason?.let { r -> " ($r)" } ?: "")) }
        return Ack(m.id, true)
    }

    private fun onOffer(m: FileOffer): Ack {
        val accept: FileAccept
        synchronized(lock) {
            var i = ins[m.fileId]
            if (i != null && i.state == TransferInfo.State.DONE) return Ack(m.id, true)
            if (i == null || i.sink == null || i.state != TransferInfo.State.ACTIVE) {
                val sink = runCatching { store.open(m.fileId, sanitize(m.name), m.size, m.mime, m.destDir) }.getOrElse {
                    return Ack(m.id, false, when (it) { is SecurityException -> "permission_denied"; is java.io.FileNotFoundException -> "not_found"; else -> "failed" })
                }
                if (sink.written > m.size) { sink.discard(); return Ack(m.id, false, "failed") }
                i = In(m.fileId, sanitize(m.name), m.size, sink)
                ins[m.fileId] = i
                if (m.fileId !in order) order += m.fileId
            }
            i.transferred = i.sink!!.written
            accept = FileAccept(m.fileId, i.sink!!.written)
        }
        publish(force = true)
        transport.queueAction(accept)
        return Ack(m.id, true)
    }

    private fun onChunk(m: FileChunk, payload: ByteArray): Ack {
        synchronized(lock) {
            val i = ins[m.fileId] ?: return Ack(m.id, false, "not_found")
            val sink = i.sink ?: return Ack(m.id, false, "not_found")
            if (m.offset != sink.written) return Ack(m.id, false, "bad_offset")
            runCatching { sink.write(payload) }.onFailure { return Ack(m.id, false, "failed") }
            i.transferred = sink.written
        }
        publish()
        return Ack(m.id, true)
    }

    private fun onDone(m: FileDone): FeatureResult {
        val i = synchronized(lock) { ins[m.fileId] } ?: return FeatureResult.Handled(Ack(m.id, false, "not_found"))
        synchronized(lock) {
            if (i.state == TransferInfo.State.DONE) return FeatureResult.Handled(Ack(m.id, true)) // ack was lost
            val sink = i.sink ?: return FeatureResult.Handled(Ack(m.id, false, "not_found"))
            if (sink.written != i.size) return FeatureResult.Handled(Ack(m.id, false, "bad_offset"))
            i.state = TransferInfo.State.VERIFYING
        }
        publish(force = true)
        worker.execute { // hashing can take a while: ack later (§5.2)
            val sink = synchronized(lock) { i.sink } ?: return@execute
            val ok = runCatching { sink.sha256() == m.sha256 }.getOrDefault(false)
            val ack = if (ok) {
                val loc = runCatching { sink.finish() }.getOrNull()
                synchronized(lock) {
                    if (loc != null) { i.state = TransferInfo.State.DONE; i.location = loc } else { i.state = TransferInfo.State.FAILED; i.error = "couldn't save" }
                    i.sink = null
                }
                Ack(m.id, loc != null, if (loc == null) "failed" else null)
            } else {
                sink.discard()
                synchronized(lock) { i.state = TransferInfo.State.FAILED; i.error = "file damaged in transit"; i.sink = null }
                Ack(m.id, false, "sha256_mismatch")
            }
            transport.sendNow(ack)
            publish(force = true)
            onFinished(i.info())
        }
        return FeatureResult.Deferred
    }

    private fun onCancel(m: FileCancel): Ack {
        val notify = synchronized(lock) {
            outs[m.fileId]?.takeIf { !it.info().finished }?.let { o ->
                o.state = TransferInfo.State.CANCELLED; o.error = "cancelled on the Mac"; o.inflight.clear(); o.src.close(); o.info()
            } ?: ins[m.fileId]?.takeIf { !it.info().finished }?.let { i ->
                i.state = TransferInfo.State.CANCELLED; i.error = "cancelled on the Mac"; i.sink?.discard(); i.sink = null; i.info()
            }
        }
        if (notify != null) { publish(force = true); onFinished(notify) }
        return Ack(m.id, true)
    }

    // ---------------------------------------------------------------- state

    private fun publish(force: Boolean = false) {
        val now = nowMs()
        if (!force && now - lastPublish < 250) return
        lastPublish = now
        _transfers.value = synchronized(lock) {
            // drop old finished entries
            val finished = order.filter { (outs[it]?.info() ?: ins[it]?.info())?.finished == true }
            if (finished.size > KEEP_FINISHED) finished.take(finished.size - KEEP_FINISHED).forEach { id ->
                order.remove(id); outs.remove(id); ins.remove(id)
            }
            order.mapNotNull { outs[it]?.info() ?: ins[it]?.info() }.reversed()
        }
    }
}
