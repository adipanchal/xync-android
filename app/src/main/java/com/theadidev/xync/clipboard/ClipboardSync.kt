package com.theadidev.xync.clipboard

import com.theadidev.xync.connection.Feature
import com.theadidev.xync.connection.FeatureResult
import com.theadidev.xync.crypto.hex
import com.theadidev.xync.crypto.sha256
import com.theadidev.xync.protocol.ClipboardMsg
import com.theadidev.xync.protocol.ClipboardView
import com.theadidev.xync.protocol.Msg
import com.theadidev.xync.protocol.SyncSnapshot
import com.theadidev.xync.protocol.nowMs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** How the phone writes the clipboard (Android implementation in AndroidClipboard; fakes in tests). */
interface ClipboardIO {
    fun write(text: String)
}

/** Small persistent store so the snapshot's {hash, ts} survives app restarts (text stays in memory). */
interface ClipStore {
    fun load(): Pair<String, Long>?
    fun save(hash: String, ts: Long)
}

/**
 * Clipboard sync (PROTOCOL.md §6.3, §5.4, §5.5). Pure JVM: sending, applying with echo prevention,
 * the snapshot {hash, ts} and catch-up after reconnect.
 */
class ClipboardSync(
    private val deviceId: String,
    private val io: ClipboardIO,
    private val store: ClipStore?,
    private val send: (Msg) -> Boolean,
    private val clock: () -> Long = ::nowMs,
) : Feature {
    companion object {
        const val MAX_BYTES = 256 * 1024
        fun hashOf(text: String): String = sha256(text.toByteArray(Charsets.UTF_8)).hex()
    }

    /** The last clipboard this phone knows: copied here or received from the Mac. */
    data class Clip(val text: String?, val hash: String, val ts: Long, val fromMac: Boolean, val at: Long)

    enum class SendResult { SENT, OFFLINE, DUPLICATE, EMPTY, TOO_LARGE, DISABLED }

    private val _enabled = MutableStateFlow(true)
    val enabled: StateFlow<Boolean> = _enabled
    private val _last = MutableStateFlow(store?.load()?.let { (h, ts) -> Clip(null, h, ts, fromMac = false, at = ts) })
    val last: StateFlow<Clip?> = _last

    fun setEnabled(on: Boolean) {
        _enabled.value = on
    }

    /** Text copied on the phone (accessibility, tile, share, foreground). */
    @Synchronized
    fun sendLocal(text: String?): SendResult {
        if (!_enabled.value) return SendResult.DISABLED
        if (text.isNullOrEmpty()) return SendResult.EMPTY
        if (text.toByteArray(Charsets.UTF_8).size > MAX_BYTES) return SendResult.TOO_LARGE
        val h = hashOf(text)
        val cur = _last.value
        if (h == cur?.hash) {
            // The Mac already has exactly this (it sent it, or we did): only resend our own copy.
            return if (cur.fromMac || cur.text == null) SendResult.DUPLICATE else resend(cur)
        }
        val now = clock()
        _last.value = Clip(text, h, now, fromMac = false, at = now)
        store?.save(h, now)
        return if (send(ClipboardMsg(text, h, deviceId, ts = now))) SendResult.SENT else SendResult.OFFLINE
    }

    /** The user explicitly sent the same text again (tile/share): send it again with its original ts. */
    private fun resend(c: Clip): SendResult =
        if (send(ClipboardMsg(c.text!!, c.hash, deviceId, ts = c.ts))) SendResult.SENT else SendResult.OFFLINE

    override fun onMessage(msg: Msg, payload: ByteArray): FeatureResult {
        if (msg !is ClipboardMsg) return FeatureResult.NotMine
        apply(msg)
        return FeatureResult.Handled()
    }

    @Synchronized
    private fun apply(m: ClipboardMsg) {
        if (!_enabled.value || m.origin == deviceId) return
        if (m.text.toByteArray(Charsets.UTF_8).size > MAX_BYTES || hashOf(m.text) != m.hash) return
        if (m.hash == _last.value?.hash) return
        _last.value = Clip(m.text, m.hash, m.ts, fromMac = true, at = clock())
        store?.save(m.hash, m.ts)
        io.write(m.text)
    }

    override fun contribute(snapshot: SyncSnapshot): SyncSnapshot =
        _last.value?.let { snapshot.copy(clipboard = ClipboardView(it.hash, it.ts)) } ?: snapshot

    /** §5.4 catch-up: if ours is newer (the Mac wins ties), send it. */
    override fun onPeerSnapshot(snapshot: SyncSnapshot) {
        if (!_enabled.value) return
        val mine = _last.value ?: return
        val text = mine.text ?: return
        val peer = snapshot.clipboard
        if (peer?.hash == mine.hash) return
        if (peer == null || mine.ts > peer.ts) send(ClipboardMsg(text, mine.hash, deviceId, ts = mine.ts))
    }
}
