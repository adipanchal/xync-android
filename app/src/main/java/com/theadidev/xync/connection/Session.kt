package com.theadidev.xync.connection

import com.theadidev.xync.protocol.Ack
import com.theadidev.xync.protocol.ErrorMsg
import com.theadidev.xync.protocol.Hello
import com.theadidev.xync.protocol.Msg
import com.theadidev.xync.protocol.PairConfirm
import com.theadidev.xync.protocol.PairReject
import com.theadidev.xync.protocol.PairRequest
import com.theadidev.xync.protocol.SessionResume
import com.theadidev.xync.protocol.Ping
import com.theadidev.xync.protocol.Policies
import com.theadidev.xync.protocol.Pong
import com.theadidev.xync.protocol.SyncSnapshot
import com.theadidev.xync.protocol.newId
import com.theadidev.xync.protocol.nowMs
import com.theadidev.xync.sync.ActionQueue
import com.theadidev.xync.sync.Dedupe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.EOFException
import java.io.IOException

/** What the session needs from the app. Implemented by ConnectionManager (and by tests). */
interface SessionHost {
    fun isKnownPeer(peer: Hello): Boolean
    val pairingAllowed: Boolean
    /** The user just asked to connect (§4.11): say so first. */
    fun takeResume(): Boolean = false
    fun buildSnapshot(): SyncSnapshot
    fun onPairingCode(session: Session, code: String)
    /** Set while pairing with a scanned QR code (§4.12): the Mac must be the one in it. */
    val qrPairing: QrPairing? get() = null
    /** A QR pairing started: no code to show, the phone already confirmed. */
    fun onQrPairing(session: Session) {}
    fun onPeerConfirmedPairing(session: Session) {}
    fun onPaired(session: Session)
    /** Paired session is live: the peer is authenticated (its first frame decrypted). */
    fun onConnected(session: Session)
    /** A feature message (after dedupe). */
    fun onMessage(session: Session, msg: Msg, payload: ByteArray): HostReply
    fun onAck(ack: Ack, pending: ActionQueue.Pending) {}
}

class SessionClosed(val reason: String) : Exception(reason)

sealed interface HostReply {
    /** Handled; [ack] answers an action (null = unsupported action / plain message). */
    data class Done(val ack: Ack? = null) : HostReply
    /** The ack will be sent later by the app. */
    data object Deferred : HostReply
}

/**
 * One authenticated connection after the handshake (PROTOCOL.md §4.7–§5): pairing or paired mode,
 * snapshot + queued actions on start, ack/dedupe, ping/pong and silence timeout.
 * Pure JVM; [closeTransport] must close the socket so a blocked read returns.
 */
class Session(
    val handshake: HandshakeResult,
    private val host: SessionHost,
    private val queue: ActionQueue,
    private val dedupe: Dedupe,
    private val closeTransport: () -> Unit,
    private val pingIdleMs: Long = 10_000,
    private val silenceMs: Long = 30_000,
    private val pairingTimeoutMs: Long = 120_000,
) {
    enum class State { STARTING, PAIRING, PAIRED, CLOSED }

    val peer: Hello get() = handshake.peer
    val code: String get() = handshake.keys.code
    private val channel get() = handshake.channel

    @Volatile var state = State.STARTING
        private set
    @Volatile private var lastRx = nowMs()
    @Volatile private var lastTx = nowMs()
    @Volatile private var closeReason: String? = null
    /** `error.code` the Mac sent before closing, if any (e.g. not_paired, replaced). */
    @Volatile var peerError: String? = null
        private set
    private var localConfirmed = false
    private var remoteConfirmed = false
    private var pairingStarted = 0L
    private var connectedNotified = false
    /** The peer reached a paired session at least once (used for the reconnect backoff, §2.2). */
    @Volatile var wasPaired = false
        private set

    /** Runs until the connection ends; returns the close reason. Blocking I/O on Dispatchers.IO. */
    suspend fun run(): String = withContext(Dispatchers.IO) {
        try {
            begin()
            coroutineScope {
                val live = launch { liveness() }
                try {
                    readLoop()
                } finally {
                    live.cancel()
                }
            }
            closeReason ?: "closed"
        } catch (e: SessionClosed) {
            closeReason ?: e.reason
        } catch (e: PeerErrorException) {
            peerError = e.code
            closeReason ?: "Mac error: ${e.code}"
        } catch (e: DecryptException) {
            closeReason ?: "decryption failed"
        } catch (e: EOFException) {
            closeReason ?: "connection closed by Mac"
        } catch (e: IOException) {
            closeReason ?: "socket error: ${e.message}"
        } catch (e: Exception) {
            closeReason ?: "protocol error: ${e.message}"
        } finally {
            close(closeReason ?: "closed")
        }
    }

    fun close(reason: String) {
        if (closeReason == null) closeReason = reason
        state = State.CLOSED
        runCatching { closeTransport() }
    }

    private fun begin() {
        val qr = host.qrPairing
        if (qr != null) {
            // not the Mac in the code: close without sending anything more (§4.12)
            if (!qr.matches(peer.deviceId, peer.identityPub)) throw SessionClosed(QR_MISMATCH)
            startPairing(qr)
            confirmPairing()
            return
        }
        when {
            host.isKnownPeer(peer) -> startPaired()
            host.pairingAllowed -> startPairing()
            else -> {
                send(ErrorMsg("not_paired", "This phone is paired with a different Mac"))
                throw SessionClosed("not_paired")
            }
        }
    }

    @Synchronized
    private fun startPairing(qr: QrPairing? = null) {
        state = State.PAIRING
        connectedNotified = false // the Mac forgot us mid-session: tell the host again once paired
        localConfirmed = false
        remoteConfirmed = false
        pairingStarted = nowMs()
        send(PairRequest(proof = qr?.proof(handshake.keys.transcript)))
        if (qr != null) host.onQrPairing(this) else host.onPairingCode(this, code)
    }

    private fun startPaired() {
        state = State.PAIRED
        wasPaired = true
        if (host.takeResume()) send(SessionResume())
        send(host.buildSnapshot())
        queue.expired() // dropped here; the host's TTL sweep reports them
        for (p in queue.forResend()) {
            p.sent = true
            send(p.msg, p.payload)
        }
    }

    /** User tapped Confirm. Call off the main thread. */
    fun confirmPairing() {
        synchronized(this) {
            if (state != State.PAIRING) return
            localConfirmed = true
        }
        send(PairConfirm())
        maybePaired()
    }

    /** User tapped Reject. Call off the main thread. */
    fun rejectPairing() {
        if (state != State.PAIRING) return
        runCatching { send(PairReject("user_rejected")) }
        close("pairing rejected")
    }

    private fun maybePaired() {
        synchronized(this) {
            if (state != State.PAIRING || !localConfirmed || !remoteConfirmed) return
            state = State.PAIRED
        }
        host.onPaired(this)
        startPaired()
        notifyConnected()
    }

    private fun notifyConnected() {
        synchronized(this) {
            if (connectedNotified || state != State.PAIRED || !channel.authenticated) return
            connectedNotified = true
        }
        host.onConnected(this)
    }

    /** Send any message. Thread-safe; blocking write (call off the main thread). */
    fun send(msg: Msg, payload: ByteArray = ByteArray(0)) {
        channel.send(msg, payload)
        lastTx = nowMs()
    }

    /** Queue an action (§5.2) and send it now if the session is paired. */
    fun sendAction(msg: Msg, payload: ByteArray = ByteArray(0)) {
        val p = queue.add(msg, payload)
        if (state == State.PAIRED) {
            p.sent = true
            send(msg, payload)
        }
    }

    private fun readLoop() {
        while (state != State.CLOSED) {
            val inb = channel.receive()
            lastRx = nowMs()
            notifyConnected()
            handle(inb)
        }
    }

    private fun handle(inb: Inbound) {
        val msg = inb.msg
        if (msg is ErrorMsg) throw PeerErrorException(msg.code)

        if (state == State.PAIRING) {
            when (msg) {
                is PairConfirm -> {
                    synchronized(this) { remoteConfirmed = true }
                    host.onPeerConfirmedPairing(this)
                    maybePaired()
                }
                is PairReject -> throw SessionClosed(if (msg.reason == QR_INVALID) QR_INVALID else "pairing rejected on the Mac")
                is Ping -> send(Pong(msg.id))
                else -> Unit // only pair.*, ping, pong, error during pairing
            }
            return
        }

        if (msg is PairRequest) { // the Mac lost its pairing (§4.7)
            startPairing()
            return
        }
        if (msg == null) return // unknown type: ignore

        val policy = Policies.of(inb.type)
        if (policy.dedupe) {
            val d = dedupe.check(msg.id)
            if (d is Dedupe.Result.Duplicate) {
                d.ack?.let { send(it.copy(id = newId(), ts = nowMs())) }
                return
            }
        }
        when (msg) {
            is Ping -> send(Pong(msg.id))
            is Pong -> Unit
            is Ack -> queue.ack(msg.refId)?.let { host.onAck(msg, it) }
            else -> {
                val reply = host.onMessage(this, msg, inb.payload)
                if (reply is HostReply.Deferred) return
                val ack = (reply as HostReply.Done).ack
                if (policy.ack) {
                    val a = ack ?: Ack(msg.id, ok = false, error = "unsupported")
                    if (policy.dedupe) dedupe.recordAck(msg.id, a)
                    send(a)
                }
            }
        }
    }

    private suspend fun liveness() = coroutineScope {
        while (isActive && state != State.CLOSED) {
            delay(500)
            val now = nowMs()
            when {
                now - lastRx > silenceMs -> close("no data from the Mac for ${silenceMs / 1000}s")
                state == State.PAIRING && now - pairingStarted > pairingTimeoutMs -> {
                    runCatching { send(ErrorMsg("pairing_timeout")) }
                    close("pairing timed out")
                }
                now - lastTx > pingIdleMs -> runCatching { send(Ping()) }.onFailure { close("send failed: ${it.message}") }
            }
        }
    }

    override fun toString() = "Session(${peer.name}, $state)"

    companion object {
        /** The Mac refused the QR proof: the code expired or was replaced (§4.12). */
        const val QR_INVALID = "qr_invalid"
        /** The Mac that answered isn't the one in the QR code. */
        const val QR_MISMATCH = "qr_mismatch"
    }
}
