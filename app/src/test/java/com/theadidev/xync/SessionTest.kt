package com.theadidev.xync

import com.theadidev.xync.connection.ClientHandshake
import com.theadidev.xync.connection.HostReply
import com.theadidev.xync.connection.QrPairing
import com.theadidev.xync.connection.HostPort
import com.theadidev.xync.connection.Session
import com.theadidev.xync.connection.SessionHost
import com.theadidev.xync.crypto.X25519KeyPair
import com.theadidev.xync.protocol.Ack
import com.theadidev.xync.protocol.BatteryMsg
import com.theadidev.xync.protocol.BatteryView
import com.theadidev.xync.protocol.CallAction
import com.theadidev.xync.protocol.DndView
import com.theadidev.xync.protocol.Hello
import com.theadidev.xync.protocol.Msg
import com.theadidev.xync.protocol.NotifReply
import com.theadidev.xync.protocol.Ping
import com.theadidev.xync.protocol.SyncSnapshot
import com.theadidev.xync.sync.ActionQueue
import com.theadidev.xync.sync.Dedupe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class SyncTest {
    @Test
    fun queueKeepsOrderRetriesAndExpires() {
        var now = 1_000_000L
        val q = ActionQueue { now }
        val a = q.add(NotifReply("k", "hi", ts = now))           // 2 min TTL, retried
        val b = q.add(CallAction("answer", ts = now))            // 10 s TTL, retried
        assertEquals(listOf(a, b), q.forResend())
        now += 11_000
        assertEquals(listOf(b), q.expired())
        assertEquals(listOf(a), q.forResend())
        assertEquals(a, q.ack(a.msg.id))
        assertEquals(0, q.size)
    }

    @Test
    fun dedupeRemembersAckAndEvictsOldest() {
        val d = Dedupe(capacity = 3)
        assertTrue(d.check("1") is Dedupe.Result.New)
        val ack = Ack("1", ok = true)
        d.recordAck("1", ack)
        val dup = d.check("1")
        assertTrue(dup is Dedupe.Result.Duplicate && dup.ack == ack)
        d.check("2"); d.check("3"); d.check("4")
        assertTrue("oldest evicted", d.check("1") is Dedupe.Result.New)
    }
}

/**
 * Kotlin client ⇄ Python reference Mac (tools/fakepeer.py): proves the two implementations interoperate
 * end to end. Skipped when tools/.venv is missing.
 */
class InteropTest {
    private val root = File(System.getProperty("protocolDir") ?: "../protocol").absoluteFile.parentFile
    private val python = File(root, "tools/.venv/bin/python")
    private var proc: Process? = null
    private val lines = LinkedBlockingQueue<String>()
    private val log = StringBuilder()

    private fun startMac(vararg extra: String): Int {
        assumeTrue("needs tools/.venv (run tools/run_tests.sh once)", python.canExecute())
        val port = ServerSocket(0).use { it.localPort }
        val p = ProcessBuilder(
            python.path, "tools/fakepeer.py", "--as", "mac", "--ephemeral", "--no-beacon", "--no-bonjour",
            "--port", "$port", "--name", "Interop Mac", "--show-ping", *extra,
        ).directory(root).redirectErrorStream(true).start()
        proc = p
        thread(isDaemon = true) {
            p.inputStream.bufferedReader().forEachLine { synchronized(log) { log.appendLine(it) }; lines.add(it) }
        }
        expectLine("listening on TCP")
        return port
    }

    private fun command(cmd: String) {
        proc!!.outputStream.apply { write("$cmd\n".toByteArray()); flush() }
    }

    private fun expectLine(fragment: String, timeoutMs: Long = 8000): String {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val left = deadline - System.currentTimeMillis()
            val l = lines.poll(left.coerceAtLeast(1), TimeUnit.MILLISECONDS)
                ?: throw AssertionError("timed out waiting for '$fragment'. fakepeer log:\n$log")
            if (l.contains(fragment)) return l
        }
    }

    @After
    fun tearDown() {
        testScope.cancel()
        proc?.destroy()
    }

    private inner class Host(var known: Hello? = null, val autoConfirm: Boolean = true, val qr: QrPairing? = null) : SessionHost {
        val events = LinkedBlockingQueue<String>()
        override val qrPairing get() = qr
        override fun onQrPairing(session: Session) { events.add("qr") }
        val received = LinkedBlockingQueue<Msg>()
        lateinit var session: Session
        @Volatile var resume = false
        override fun takeResume() = resume.also { resume = false }
        override fun isKnownPeer(peer: Hello) = known?.let { it.deviceId == peer.deviceId && it.identityPub == peer.identityPub } == true
        override val pairingAllowed get() = known == null
        override fun buildSnapshot() = SyncSnapshot(emptyList(), DndView(false), BatteryView(77, true))
        override fun onPairingCode(session: Session, code: String) {
            events.add("code:$code")
            if (autoConfirm) thread { session.confirmPairing() }
        }
        override fun onPaired(session: Session) { known = session.peer; events.add("paired") }
        override fun onConnected(session: Session) { events.add("connected") }
        override fun onMessage(session: Session, msg: Msg, payload: ByteArray): HostReply { received.add(msg); return HostReply.Done() }
    }

    private val testScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun connect(port: Int, deviceId: String, id: X25519KeyPair, host: Host, queue: ActionQueue = ActionQueue()): Deferred<String> {
        val sock = Socket("127.0.0.1", port)
        val hs = ClientHandshake(deviceId, "Kotlin Phone", id).run(
            DataInputStream(BufferedInputStream(sock.getInputStream())), BufferedOutputStream(sock.getOutputStream()),
        )
        val s = Session(hs, host, queue, Dedupe(), closeTransport = { sock.close() })
        host.session = s
        return testScope.async { s.run() }
    }

    private fun LinkedBlockingQueue<String>.expect(prefix: String): String =
        poll(8, TimeUnit.SECONDS)?.also { assertTrue("expected $prefix, got $it", it.startsWith(prefix)) }
            ?: throw AssertionError("timed out waiting for event $prefix. fakepeer log:\n$log")

    /** QR pairing (§4.12): no code on either side; a wrong secret or another Mac's key is refused. */
    @Test
    fun qrPairing() {
        val port = startMac("--pair", "--qr-host", "127.0.0.1")
        val uri = Regex("xync://[^\\s\u001b]+").find(expectLine("QR: xync://"))!!.value
        val code = QrPairing.parse(uri)!!
        assertEquals(listOf(HostPort("127.0.0.1", port)), code.addresses)

        // another Mac's key in the code: closed before anything is sent
        val fake = QrPairing(code.deviceId, code.name, X25519KeyPair.generate().pub, code.secret, code.addresses)
        assertEquals(Session.QR_MISMATCH, runBlocking { connect(port, UUID.randomUUID().toString(), X25519KeyPair.generate(), Host(qr = fake)).await() })

        // a wrong secret: the Mac refuses
        val wrong = QrPairing(code.deviceId, code.name, code.identityPub, ByteArray(16), code.addresses)
        assertEquals(Session.QR_INVALID, runBlocking { connect(port, UUID.randomUUID().toString(), X25519KeyPair.generate(), Host(qr = wrong)).await() })
        expectLine("qr_invalid")

        // the real code: paired with no code to compare
        val host = Host(autoConfirm = false, qr = code)
        connect(port, UUID.randomUUID().toString(), X25519KeyPair.generate(), host)
        host.events.expect("qr")
        host.events.expect("paired")
        host.events.expect("connected")
        expectLine("QR proof ok")
    }

    @Test
    fun pairReconnectBatteryAndActions() {
        val port = startMac("--pair", "--auto-confirm")
        val deviceId = UUID.randomUUID().toString()
        val identity = X25519KeyPair.generate()
        val host = Host()

        // 1) pairing: both sides derive the same code
        val run1 = connect(port, deviceId, identity, host)
        val code = host.events.expect("code:").removePrefix("code:")
        assertTrue("fakepeer shows the same code", expectLine("PAIRING with").contains("code: $code"))
        host.events.expect("paired")
        host.events.expect("connected")
        val snap = host.received.poll(5, TimeUnit.SECONDS)
        assertTrue("Mac snapshot received", snap is SyncSnapshot)
        expectLine("<- sync.snapshot")

        // 2) battery + an action the phone doesn't support yet -> ack ok=false "unsupported"
        host.session.send(BatteryMsg(42, false))
        expectLine("<- battery {\"level\": 42")
        command("send notif.reply")
        expectLine("acked: FAILED (unsupported)")
        host.session.send(Ping())
        expectLine("<- ping")
        host.session.close("test reconnect")
        runBlocking { withTimeout(5000) { run1.await() } }

        // 3) reconnect: known Mac, no pairing, snapshot flows again
        val host2 = Host(known = host.known)
        val run2 = connect(port, deviceId, identity, host2)
        host2.events.expect("connected")
        expectLine("handshake ok with paired android 'Kotlin Phone'")
        assertTrue(host2.received.poll(5, TimeUnit.SECONDS) is SyncSnapshot)

        // 4) the Mac forgets the phone -> next connection is refused with not_paired
        command("forget")
        host2.session.close("again")
        runBlocking { withTimeout(5000) { run2.await() } }
        val host3 = Host(known = host.known)
        val run3 = connect(port, deviceId, identity, host3)
        val reason = runBlocking { withTimeout(8000) { run3.await() } }
        assertEquals("Mac error: not_paired", reason)
        assertEquals("not_paired", host3.session.peerError)

        // 5) the Mac pairs again while the phone still knows it: the phone must report "connected" after the
        //    new pairing too, or its dialog stays on "Waiting…"
        command("pair")
        expectLine("pairing mode ON")
        val host4 = Host(known = host.known)
        connect(port, deviceId, identity, host4)
        val seen = generateSequence { host4.events.poll(8, TimeUnit.SECONDS) }.takeWhile { it != "paired" }.toList()
        assertTrue("shows the code, got $seen", seen.any { it.startsWith("code:") })
        host4.events.expect("connected")
        host4.session.close("done")
    }

    @Test
    fun pausedOnTheMacUntilTheUserReconnects() {
        val port = startMac("--pair", "--auto-confirm")
        val deviceId = UUID.randomUUID().toString()
        val identity = X25519KeyPair.generate()
        val host = Host()
        val run = connect(port, deviceId, identity, host)
        host.events.expect("code:"); host.events.expect("paired"); host.events.expect("connected")

        command("pause") // "Disconnect" on the Mac
        runBlocking { withTimeout(5000) { run.await() } }
        assertEquals("paused", host.session.peerError)

        val auto = Host(known = host.known) // an automatic reconnect is refused
        runBlocking { withTimeout(5000) { connect(port, deviceId, identity, auto).await() } }
        assertEquals("paused", auto.session.peerError)

        val asked = Host(known = host.known).apply { resume = true } // the user tapped Reconnect
        connect(port, deviceId, identity, asked)
        asked.events.expect("connected")
        expectLine("the phone's user reconnected")
        asked.session.close("done")
    }
}
