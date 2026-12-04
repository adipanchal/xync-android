package com.theadidev.xync.connection

import android.app.NotificationManager
import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.theadidev.xync.crypto.IdentityStore
import com.theadidev.xync.pairing.PairingStore
import com.theadidev.xync.protocol.Ack
import com.theadidev.xync.protocol.BatteryMsg
import com.theadidev.xync.protocol.BatteryView
import com.theadidev.xync.protocol.DndView
import com.theadidev.xync.protocol.Hello
import com.theadidev.xync.protocol.Msg
import com.theadidev.xync.protocol.PROTOCOL_VERSION
import com.theadidev.xync.protocol.SyncSnapshot
import com.theadidev.xync.sync.ActionQueue
import com.theadidev.xync.sync.Dedupe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/** What the UI and the status notification show. */
sealed interface ConnStatus {
    data object Stopped : ConnStatus
    data object NotPaired : ConnStatus
    data class Searching(val macName: String) : ConnStatus
    data class Connecting(val macName: String, val address: String) : ConnStatus
    data class Pairing(
        val macName: String,
        val code: String,
        val localConfirmed: Boolean = false,
        val macConfirmed: Boolean = false,
        /** Scanned the Mac's QR code: no code to compare (§4.12). */
        val viaQr: Boolean = false,
    ) : ConnStatus
    data class Connected(val macName: String, val address: String) : ConnStatus
    data class VersionMismatch(val peerVersion: Int) : ConnStatus
    data class Rejected(val message: String) : ConnStatus
    /** Disconnected on the Mac, still paired (§4.11). */
    data class PausedByMac(val macName: String) : ConnStatus
}

/**
 * Phone-side connection loop (PROTOCOL.md §2.2): candidates (fresh discovery → cached → stale
 * discovery → manual), connect, handshake, run a [Session], back off 1→30 s, react to network
 * changes and to the Mac showing up at a new address.
 */
class ConnectionManager(
    private val ctx: Context,
    private val identity: IdentityStore,
    private val pairing: PairingStore,
    private val settings: ConnectionSettings,
) {
    private companion object {
        const val TAG = "XyncConn"
        const val CONNECT_TIMEOUT_MS = 3_000
        const val HANDSHAKE_TIMEOUT_MS = 10_000
        const val FRESH_MS = 6_000L
        /** Beacons come every 2 s: an address silent this long (2 missed beacons) is gone. */
        const val MOVED_MS = 4_500L
        const val MAX_BACKOFF_MS = 30_000L
        /** After the Mac refused us (§2.2): try this often for a while, then every [MAX_BACKOFF_MS]. */
        const val REFUSED_RETRY_MS = 5_000L
        const val REFUSED_EAGER_MS = 5 * 60_000L
    }

    private data class Target(val address: HostPort, val name: String, val why: String)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val kick = Channel<String>(Channel.CONFLATED)
    private var loopJob: Job? = null
    private var lastLoop: Job? = null
    private var ttlJob: Job? = null

    private val _status = MutableStateFlow<ConnStatus>(ConnStatus.Stopped)
    val status: StateFlow<ConnStatus> = _status
    private val _notice = MutableStateFlow<String?>(null)
    /** One-line explanation of the last disconnect / failure (shown under the status). */
    val notice: StateFlow<String?> = _notice
    private val _userPairing = MutableStateFlow(false)
    /** True while the user is choosing a Mac to pair with (always true when not paired). */
    val pairingMode: StateFlow<Boolean> = _userPairing

    val discovery = Discovery(ctx, scope, ::onDiscovered)
    private val network = NetworkMonitor(ctx, ::onNetworkChanged)

    private val features = java.util.concurrent.CopyOnWriteArrayList<Feature>()
    private val queue = ActionQueue()
    private val dedupe = Dedupe()
    @Volatile private var session: Session? = null
    @Volatile private var socket: Socket? = null
    @Volatile private var currentHost: HostPort? = null
    @Volatile private var pairingTarget: Target? = null
    /** The scanned QR code while pairing with it (§4.12). */
    @Volatile private var qrPairing: QrPairing? = null
    @Volatile private var versionMismatch = false
    /** When the Mac first refused us (not_paired / paused), null while it doesn't. */
    @Volatile private var refusedSince: Long? = null
    /** The user asked to connect and the Mac hasn't heard it yet (§4.11). */
    private val resume = AtomicBoolean(false)
    @Volatile private var battery: BatteryView? = null
    @Volatile var macSnapshot: SyncSnapshot? = null
        private set

    private val isPairingAllowed get() = pairing.current == null || _userPairing.value

    // ------------------------------------------------------------------ lifecycle

    fun start() {
        if (loopJob != null) return
        Log.i(TAG, "start: deviceId=${identity.deviceId} name=${identity.name}")
        _notice.value = null
        discovery.start()
        network.start()
        val previous = lastLoop // after a quick off/on it may still be closing its socket
        loopJob = scope.launch {
            previous?.join()
            try { loop() } finally { _status.value = ConnStatus.Stopped }
        }.also { lastLoop = it }
        ttlJob = scope.launch {
            while (isActive) {
                // first thing after a start: what waited while Xync was off may be too old to send
                queue.expired().forEach { Log.w(TAG, "action ${it.msg.id} expired"); actionResult(it.msg, false, "expired") }
                delay(1000)
            }
        }
    }

    fun stop() {
        loopJob?.cancel(); loopJob = null
        ttlJob?.cancel(); ttlJob = null
        session?.close("app stopped")
        runCatching { socket?.close() }
        discovery.stop()
        network.stop()
        _status.value = ConnStatus.Stopped
    }

    // ------------------------------------------------------------------ user actions

    /** Start pairing with a Mac from the discovered list. */
    fun pairWith(mac: DiscoveredMac) = pairWithAddress(mac.address, mac.name)

    fun pairWithAddress(address: HostPort, name: String = address.host) {
        _userPairing.value = true
        _notice.value = null
        refusedSince = null
        resume.set(true)
        pairingTarget = Target(address, name, "pairing")
        session?.close("switching Mac")
        kick.trySend("pair")
    }

    /** Pair with the Mac in a scanned QR code (§4.12): its addresses first, then discovery by its id. */
    fun pairWithQr(code: QrPairing) {
        Log.i(TAG, "pairing by QR code: $code")
        _userPairing.value = true
        _notice.value = null
        refusedSince = null
        qrPairing = code
        val first = code.addresses.firstOrNull() ?: discovery.macs.value[code.deviceId]?.address ?: HostPort(code.name, HostPort.DEFAULT_PORT)
        pairingTarget = Target(first, code.name, "QR code")
        session?.close("switching Mac")
        kick.trySend("qr")
    }

    /** "Pair with another Mac": show the list; the current pairing stays until a new one completes. */
    fun enterPairingMode() {
        _userPairing.value = true
        if (pairingTarget == null) _notice.value = null // old news from the last connection
        if (session == null) _status.value = ConnStatus.NotPaired
    }

    fun cancelPairingMode() {
        _userPairing.value = false
        pairingTarget = null
        qrPairing = null
        kick.trySend("cancel pairing")
    }

    fun confirmPairing() {
        _status.update { if (it is ConnStatus.Pairing) it.copy(localConfirmed = true) else it }
        scope.launch(Dispatchers.IO) { session?.confirmPairing() }
    }

    fun rejectPairing() {
        scope.launch(Dispatchers.IO) { session?.rejectPairing() }
    }

    fun forgetMac() {
        pairing.forget()
        settings.lastWorking = null
        _userPairing.value = false
        pairingTarget = null
        qrPairing = null
        refusedSince = null
        resume.set(false)
        session?.close("forgot this Mac")
        kick.trySend("forget")
    }

    /** The user wants to connect now, also if it was disconnected on the Mac (§4.11) or a version didn't match. */
    fun retry() {
        versionMismatch = false
        refusedSince = null
        if (session == null) resume.set(true)
        _notice.value = null
        kick.trySend("retry")
    }

    fun updateBattery(level: Int, charging: Boolean) {
        val b = BatteryView(level, charging)
        if (b == battery) return
        battery = b
        val s = session ?: return
        if (s.state == Session.State.PAIRED) scope.launch(Dispatchers.IO) { runCatching { s.send(BatteryMsg(level, charging)) } }
    }

    fun register(feature: Feature) {
        features += feature
    }

    /** True while a paired session is live. */
    val isConnected: Boolean get() = session?.state == Session.State.PAIRED

    /** Send a plain (non-action) message now if connected. Returns false when offline. */
    fun send(msg: Msg): Boolean {
        val s = session ?: return false
        if (s.state != Session.State.PAIRED) return false
        scope.launch(Dispatchers.IO) { runCatching { s.send(msg) } }
        return true
    }

    /**
     * Send now, blocking the calling thread (never the main thread), preserving call order.
     * [action] = goes through the ack queue. Returns false when no paired session is live.
     */
    fun sendNow(msg: Msg, payload: ByteArray = ByteArray(0), action: Boolean = false): Boolean {
        val s = session ?: return false
        if (s.state != Session.State.PAIRED) return false
        return runCatching { if (action) s.sendAction(msg, payload) else s.send(msg, payload) }.isSuccess
    }

    private fun actionResult(msg: Msg, ok: Boolean, error: String?) {
        features.forEach { runCatching { it.onActionResult(msg, ok, error) }.onFailure { e -> Log.w(TAG, "feature", e) } }
    }

    /** Send a fresh sync.snapshot now (PROTOCOL.md §5.4: allowed mid-session). */
    fun resendSnapshot() {
        val s = session ?: return
        if (s.state != Session.State.PAIRED) return
        scope.launch(Dispatchers.IO) {
            val snap = host.buildSnapshot()
            Log.i(TAG, "re-sending snapshot (${snap.notifications.size} notifications: ${snap.notifications.joinToString { it.appName }})")
            runCatching { s.send(snap) }
        }
    }

    /** Queue an action for the Mac (used by later features). */
    fun sendAction(msg: Msg) {
        scope.launch(Dispatchers.IO) {
            session?.sendAction(msg) ?: queue.add(msg)
        }
    }

    // ------------------------------------------------------------------ events

    private fun onNetworkChanged(why: String) {
        Log.i(TAG, "network event: $why")
        discovery.restartNsd()
        session?.close("network changed") ?: runCatching { socket?.close() }
        kick.trySend(why)
    }

    private fun onDiscovered(mac: DiscoveredMac) {
        if (versionMismatch && mac.version == PROTOCOL_VERSION) {
            versionMismatch = false
            kick.trySend("Mac now speaks v${mac.version}")
        }
        val paired = pairing.current
        if (paired == null || mac.id != paired.deviceId) return
        val s = session
        val cur = currentHost
        if (s == null) {
            if (refusedSince == null) kick.trySend("Mac seen at ${mac.address}")
        } else if (cur != null && cur.host != mac.host && s.state == Session.State.PAIRED) {
            // The Mac shows up somewhere else. If its old address went quiet, it moved: reconnect now
            // instead of waiting for the 30 s silence timeout (multi-homed Macs keep both fresh).
            val oldSeen = discovery.lastSeenFrom(mac.id, cur.host)
            if (oldSeen == null || mac.lastSeen - oldSeen > MOVED_MS) {
                Log.i(TAG, "Mac moved from $cur to ${mac.address}")
                s.close("Mac moved to ${mac.address}")
            }
        }
    }

    // ------------------------------------------------------------------ main loop

    private suspend fun waitKick(timeoutMs: Long?): Boolean {
        if (timeoutMs == null) {
            kick.receive(); return true
        }
        return withTimeoutOrNull(timeoutMs) { kick.receive() } != null
    }

    private fun candidates(): List<Target> {
        val paired = pairing.current
        if (paired == null || _userPairing.value) {
            val qr = qrPairing
            if (qr != null && pairingTarget != null) {
                val out = LinkedHashMap<HostPort, Target>()
                qr.addresses.forEach { out[it] = Target(it, qr.name, "QR code") }
                discovery.macs.value[qr.deviceId]?.let { out.putIfAbsent(it.address, Target(it.address, qr.name, "discovered (QR code's Mac)")) }
                return out.values.toList().ifEmpty { listOfNotNull(pairingTarget) }
            }
            return listOfNotNull(pairingTarget)
        }
        val out = LinkedHashMap<HostPort, Target>()
        val seen = discovery.macs.value[paired.deviceId]
        if (seen != null && seen.ageMs() < FRESH_MS) out[seen.address] = Target(seen.address, paired.name, "discovered via ${seen.via}")
        settings.lastWorking?.let { out.putIfAbsent(it, Target(it, paired.name, "last address")) }
        if (seen != null) out.putIfAbsent(seen.address, Target(seen.address, paired.name, "seen ${seen.ageMs() / 1000}s ago"))
        settings.manual?.let { out.putIfAbsent(it, Target(it, paired.name, "manual address")) }
        return out.values.toList()
    }

    private suspend fun loop() {
        var backoff = 1000L
        while (scope.isActive) {
            if (versionMismatch) {
                waitKick(null); continue
            }
            val targets = candidates()
            val paired = pairing.current
            if (targets.isEmpty()) {
                _status.value = if (paired == null || _userPairing.value) ConnStatus.NotPaired else ConnStatus.Searching(paired.name)
                val kicked = waitKick(if (paired == null || _userPairing.value) null else backoff)
                backoff = if (kicked) 1000 else minOf(backoff * 2, MAX_BACKOFF_MS)
                continue
            }
            val pairingAttempt = pairingTarget
            var reachedPaired = false
            var reachedAny = false
            for (t in targets) {
                if (!scope.isActive) return
                if (refusedSince == null) _status.value = ConnStatus.Connecting(t.name, t.address.toString())
                val sock = connect(t) ?: continue
                reachedAny = true
                reachedPaired = runSession(sock, t)
                break
            }
            if (!reachedAny && pairingAttempt != null && qrPairing != null) {
                _notice.value = "Couldn't reach ${pairingAttempt.name}. Make sure your phone and your Mac are on the same Wi-Fi, then scan again."
            } else if (!reachedAny && pairingAttempt != null) {
                _notice.value = "Couldn't reach ${pairingAttempt.name} at ${pairingAttempt.address}. On the Mac, allow Xync in " +
                    "System Settings → Privacy & Security → Local Network, then try again."
            }
            // A pairing attempt that ended without success goes back to the list (unless the user
            // already picked another Mac meanwhile).
            if (pairingAttempt != null && pairingTarget === pairingAttempt) {
                pairingTarget = null
                qrPairing = null
            }
            if (reachedPaired) backoff = 1000
            if (versionMismatch) continue
            val p = pairing.current
            if (p == null || _userPairing.value) _status.value = ConnStatus.NotPaired
            else if (refusedSince == null) _status.value = ConnStatus.Searching(p.name)
            refusedSince?.let { backoff = if (SystemClock.elapsedRealtime() - it < REFUSED_EAGER_MS) REFUSED_RETRY_MS else MAX_BACKOFF_MS }
            Log.i(TAG, "reconnect in ${backoff}ms")
            val kicked = waitKick(backoff)
            backoff = if (kicked) 1000 else minOf(backoff * 2, MAX_BACKOFF_MS)
        }
    }

    private suspend fun connect(t: Target): Socket? = withContext(Dispatchers.IO) {
        try {
            val addr = InetAddress.getByName(t.address.host)
            val net = network.networkFor(addr)
            val s = net?.socketFactory?.createSocket() ?: Socket()
            s.tcpNoDelay = true
            s.keepAlive = true
            socket = s
            s.connect(InetSocketAddress(addr, t.address.port), CONNECT_TIMEOUT_MS)
            Log.i(TAG, "connected to ${t.address} (${t.why})${if (net != null) " via $net" else ""}")
            s
        } catch (e: Exception) {
            Log.i(TAG, "connect ${t.address} failed: ${e.message}")
            runCatching { socket?.close() }
            socket = null
            null
        }
    }

    /** Handshake + session. Returns true if the session reached the paired state. */
    private suspend fun runSession(sock: Socket, t: Target): Boolean {
        currentHost = t.address
        try {
            val input = DataInputStream(BufferedInputStream(sock.getInputStream(), 65536))
            val output = BufferedOutputStream(sock.getOutputStream(), 65536)
            sock.soTimeout = HANDSHAKE_TIMEOUT_MS
            val hs = withContext(Dispatchers.IO) {
                ClientHandshake(identity.deviceId, identity.name, identity.keyPair).run(input, output)
            }
            sock.soTimeout = 0
            val s = Session(hs, host, queue, dedupe, closeTransport = { runCatching { sock.close() } })
            session = s
            val reason = s.run()
            Log.i(TAG, "session with ${hs.peer.name} ended: $reason")
            val qrExpired = "This QR code has expired. On your Mac, click \"Connect a phone\" again and scan the new code."
            when {
                reason == Session.QR_INVALID -> { _notice.value = qrExpired; return s.wasPaired }
                reason == Session.QR_MISMATCH -> { _notice.value = "That QR code is from a different Mac."; return s.wasPaired }
                s.peerError == "not_paired" && qrPairing != null && _userPairing.value -> { _notice.value = qrExpired; return s.wasPaired }
            }
            when (s.peerError) {
                "not_paired" -> {
                    refused()
                    _status.value = ConnStatus.Rejected("${hs.peer.name} doesn't recognise this phone. On the Mac choose \"Connect a phone\", then confirm here.")
                }
                "paused" -> {
                    refused()
                    _status.value = ConnStatus.PausedByMac(hs.peer.name)
                }
                "replaced" -> _notice.value = "Replaced by a newer connection"
                null -> _notice.value = reason
                else -> _notice.value = "Mac closed the connection (${s.peerError})"
            }
            return s.wasPaired
        } catch (e: VersionMismatchException) {
            versionMismatch = true
            _status.value = ConnStatus.VersionMismatch(e.peerVersion)
        } catch (e: PeerErrorException) {
            if (e.code == "version_mismatch") {
                versionMismatch = true
                _status.value = ConnStatus.VersionMismatch(-1)
            } else {
                _notice.value = "Mac refused the connection (${e.code})"
            }
        } catch (e: CancellationException) {
            throw e // stopped
        } catch (e: Exception) {
            Log.i(TAG, "handshake with ${t.address} failed: $e")
            _notice.value = "Handshake failed: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            session = null
            socket = null
            currentHost = null
            runCatching { sock.close() }
            queue.dropNonRetry().forEach { actionResult(it.msg, false, "disconnected") }
        }
        return false
    }

    private fun refused() {
        if (refusedSince == null) refusedSince = SystemClock.elapsedRealtime()
    }

    // ------------------------------------------------------------------ session host

    private val host = object : SessionHost {
        override fun isKnownPeer(peer: Hello) = pairing.isKnown(peer) && !(_userPairing.value && pairingTarget != null)
        override val pairingAllowed get() = isPairingAllowed
        override val qrPairing get() = this@ConnectionManager.qrPairing.takeIf { _userPairing.value }

        override fun onQrPairing(session: Session) {
            _status.value = ConnStatus.Pairing(session.peer.name, session.code, localConfirmed = true, viaQr = true)
        }

        override fun takeResume() = resume.getAndSet(false)

        override fun buildSnapshot() = features.fold(
            SyncSnapshot(notifications = emptyList(), dnd = DndView(dndOn()), battery = battery),
        ) { snap, f -> f.contribute(snap) }

        override fun onPairingCode(session: Session, code: String) {
            _status.value = ConnStatus.Pairing(session.peer.name, code)
        }

        override fun onPeerConfirmedPairing(session: Session) {
            _status.update { if (it is ConnStatus.Pairing) it.copy(macConfirmed = true) else it } // atomic: Connected may be set meanwhile
        }

        override fun onPaired(session: Session) {
            pairing.save(session.peer)
            currentHost?.let { settings.lastWorking = it }
            _userPairing.value = false
            pairingTarget = null
            this@ConnectionManager.qrPairing = null
            _notice.value = null
        }

        override fun onConnected(session: Session) {
            currentHost?.let { settings.lastWorking = it }
            _notice.value = null
            refusedSince = null
            _status.value = ConnStatus.Connected(session.peer.name, currentHost?.toString() ?: "")
        }

        override fun onMessage(session: Session, msg: Msg, payload: ByteArray): HostReply {
            if (msg is SyncSnapshot) {
                macSnapshot = msg
                features.forEach { runCatching { it.onPeerSnapshot(msg) }.onFailure { e -> Log.w(TAG, "feature", e) } }
                return HostReply.Done()
            }
            for (f in features) {
                when (val r = runCatching { f.onMessage(msg, payload) }.getOrElse { Log.w(TAG, "feature", it); FeatureResult.NotMine }) {
                    is FeatureResult.Handled -> return HostReply.Done(r.ack)
                    FeatureResult.Deferred -> return HostReply.Deferred
                    FeatureResult.NotMine -> Unit
                }
            }
            Log.d(TAG, "unhandled ${msg::class.simpleName}")
            return HostReply.Done() // unsupported actions get ack ok=false "unsupported"
        }

        override fun onAck(ack: Ack, pending: ActionQueue.Pending) = actionResult(pending.msg, ack.ok, ack.error)
    }

    private fun dndOn(): Boolean {
        val f = ctx.getSystemService(NotificationManager::class.java).currentInterruptionFilter
        return f != NotificationManager.INTERRUPTION_FILTER_ALL && f != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
    }
}
