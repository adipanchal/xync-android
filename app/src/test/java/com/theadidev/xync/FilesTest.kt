package com.theadidev.xync

import com.theadidev.xync.connection.ClientHandshake
import com.theadidev.xync.connection.FeatureResult
import com.theadidev.xync.connection.HostReply
import com.theadidev.xync.connection.Session
import com.theadidev.xync.connection.SessionHost
import com.theadidev.xync.crypto.X25519KeyPair
import com.theadidev.xync.crypto.hex
import com.theadidev.xync.crypto.sha256
import com.theadidev.xync.files.FileTransfers
import com.theadidev.xync.files.FileTransport
import com.theadidev.xync.files.IncomingSink
import com.theadidev.xync.files.IncomingStore
import com.theadidev.xync.files.OutgoingSource
import com.theadidev.xync.files.TransferInfo
import com.theadidev.xync.protocol.Ack
import com.theadidev.xync.protocol.DndView
import com.theadidev.xync.protocol.Hello
import com.theadidev.xync.protocol.Msg
import com.theadidev.xync.protocol.SyncSnapshot
import com.theadidev.xync.sync.ActionQueue
import com.theadidev.xync.sync.Dedupe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random

class FileNameTest {
    @Test
    fun sanitize() {
        assertEquals("etcpasswd", FileTransfers.sanitize("../../etc/passwd"))
        assertEquals("file", FileTransfers.sanitize("..."))
        assertEquals("abcd.txt", FileTransfers.sanitize("a\\nb:c/d.txt".replace("\\n", "\n")))
        assertEquals(200, FileTransfers.sanitize("x".repeat(500)).length)
    }
}

/** Kotlin Session + FileTransfers ⇄ Python reference Mac (fakepeer) with a dropped connection mid-transfer. */
class FilesInteropTest {
    private val root = File(System.getProperty("protocolDir") ?: "../protocol").absoluteFile.parentFile
    private val python = File(root, "tools/.venv/bin/python")
    private var proc: Process? = null
    private val lines = LinkedBlockingQueue<String>()
    private val log = StringBuilder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tmp = Files.createTempDirectory("xync-files").toFile()

    @After
    fun tearDown() {
        scope.cancel(); proc?.destroy(); tmp.deleteRecursively()
    }

    private class MemSource(override val name: String, val data: ByteArray) : OutgoingSource {
        override val size = data.size.toLong()
        override val mime = "application/octet-stream"
        override fun read(offset: Long, len: Int) = data.copyOfRange(offset.toInt(), offset.toInt() + len)
        override fun sha256() = sha256(data).hex()
        override fun close() {}
    }

    private class MemStore : IncomingStore {
        val files = HashMap<String, ByteArrayOutputStream>()
        val finished = HashMap<String, ByteArray>()
        override fun open(fileId: String, name: String, size: Long, mime: String, destDir: String?): IncomingSink {
            val buf = files.getOrPut(fileId) { ByteArrayOutputStream() }
            return object : IncomingSink {
                override val written get() = buf.size().toLong()
                override fun write(bytes: ByteArray) = buf.write(bytes)
                override fun sha256() = sha256(buf.toByteArray()).hex()
                override fun finish(): String { finished[name] = buf.toByteArray(); return "mem:$name" }
                override fun discard() { files.remove(fileId) }
            }
        }
    }

    private fun startMac(): Int {
        assumeTrue("needs tools/.venv", python.canExecute())
        val port = ServerSocket(0).use { it.localPort }
        val p = ProcessBuilder(python.path, "tools/fakepeer.py", "--as", "mac", "--ephemeral", "--no-beacon", "--no-bonjour",
            "--port", "$port", "--pair", "--auto-confirm", "--files-dir", File(tmp, "mac").path, "--drop-after-chunks", "3")
            .directory(root).redirectErrorStream(true).start()
        proc = p
        thread(isDaemon = true) { p.inputStream.bufferedReader().forEachLine { synchronized(log) { log.appendLine(it) }; lines.add(it) } }
        expect("listening on TCP")
        return port
    }

    private fun expect(fragment: String, timeoutMs: Long = 15000): String {
        val end = System.currentTimeMillis() + timeoutMs
        while (true) {
            val l = lines.poll((end - System.currentTimeMillis()).coerceAtLeast(1), TimeUnit.MILLISECONDS)
                ?: throw AssertionError("timed out waiting for '$fragment'\n$log")
            if (l.contains(fragment)) return l
        }
    }

    /** A minimal phone: reconnects whenever the session ends, like ConnectionManager. */
    private inner class Phone(val port: Int) : SessionHost {
        val id = X25519KeyPair.generate()
        val deviceId = UUID.randomUUID().toString()
        var known: Hello? = null
        val queue = ActionQueue()
        @Volatile var session: Session? = null
        val store = MemStore()
        val finished = LinkedBlockingQueue<TransferInfo>()
        val files = FileTransfers(object : FileTransport {
            override fun queueAction(msg: Msg) { val s = session; if (s != null && s.state == Session.State.PAIRED) s.sendAction(msg) else queue.add(msg) }
            override fun sendNow(msg: Msg, payload: ByteArray, action: Boolean): Boolean {
                val s = session?.takeIf { it.state == Session.State.PAIRED } ?: return false
                return runCatching { if (action) s.sendAction(msg, payload) else s.send(msg, payload) }.isSuccess
            }
        }, store, Executors.newSingleThreadExecutor()) { finished.add(it) }

        fun runForever() = scope.async {
            while (true) {
                val sock = Socket("127.0.0.1", port)
                val hs = ClientHandshake(deviceId, "Kotlin Phone", id).run(
                    DataInputStream(BufferedInputStream(sock.getInputStream())), BufferedOutputStream(sock.getOutputStream()))
                val s = Session(hs, this@Phone, queue, Dedupe(), closeTransport = { sock.close() })
                session = s
                s.run()
                session = null
                queue.dropNonRetry().forEach { files.onActionResult(it.msg, false, "disconnected") }
                Thread.sleep(200)
            }
        }

        override fun isKnownPeer(peer: Hello) = known?.deviceId == peer.deviceId
        override val pairingAllowed get() = known == null
        override fun buildSnapshot() = SyncSnapshot(emptyList(), DndView(false))
        override fun onPairingCode(session: Session, code: String) { thread { session.confirmPairing() } }
        override fun onPaired(session: Session) { known = session.peer }
        override fun onConnected(session: Session) {}
        override fun onMessage(session: Session, msg: Msg, payload: ByteArray): HostReply {
            if (msg is SyncSnapshot) { files.onPeerSnapshot(msg); return HostReply.Done() }
            return when (val r = files.onMessage(msg, payload)) {
                is FeatureResult.Handled -> HostReply.Done(r.ack)
                FeatureResult.Deferred -> HostReply.Deferred
                FeatureResult.NotMine -> HostReply.Done()
            }
        }
        override fun onAck(ack: Ack, pending: ActionQueue.Pending) = files.onActionResult(pending.msg, ack.ok, ack.error)
    }

    @Test
    fun bothDirectionsSurviveADroppedConnection() {
        val port = startMac()
        val phone = Phone(port)
        phone.runForever()
        expect("PAIRED with")

        // phone -> Mac (fakepeer drops after the 3rd chunk; the phone resumes)
        val data = Random(7).nextBytes(10 * FileTransfers.CHUNK + 777)
        phone.files.send(MemSource("from-phone.bin", data))
        val received = expect("received from-phone.bin ->").substringAfter("-> ").trim()
        assertArrayEquals(data, File(received).readBytes())
        val done = phone.finished.poll(10, TimeUnit.SECONDS)
        assertEquals(TransferInfo.State.DONE, done?.state)
        val full = synchronized(log) { log.toString() }
        org.junit.Assert.assertTrue("connection was dropped mid-transfer", full.contains("dropping the connection after 3 chunks"))
        org.junit.Assert.assertTrue("transfer resumed with a re-offer", full.contains("resuming at"))

        // Mac -> phone (count keeps going: no second drop; tested in Python for the receive side)
        val macFile = File(tmp, "from-mac.bin").apply { writeBytes(Random(9).nextBytes(3 * FileTransfers.CHUNK + 5)) }
        proc!!.outputStream.apply { write("sendfile ${macFile.path}\n".toByteArray()); flush() }
        val got = phone.finished.poll(15, TimeUnit.SECONDS) ?: throw AssertionError("nothing received\n$log")
        assertEquals(TransferInfo.State.DONE, got.state)
        assertEquals("from-mac.bin", got.name)
        assertArrayEquals(macFile.readBytes(), phone.store.finished["from-mac.bin"])
        expect("sent from-mac.bin OK")
    }
}
