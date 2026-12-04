package com.theadidev.xync.connection

import com.theadidev.xync.crypto.DirectionalCipher
import com.theadidev.xync.crypto.SessionKeys
import com.theadidev.xync.crypto.X25519KeyPair
import com.theadidev.xync.crypto.b64
import com.theadidev.xync.crypto.unb64
import com.theadidev.xync.protocol.ErrorMsg
import com.theadidev.xync.protocol.Hello
import com.theadidev.xync.protocol.HelloCommit
import com.theadidev.xync.protocol.Msg
import com.theadidev.xync.protocol.PROTOCOL_VERSION
import com.theadidev.xync.protocol.ProtocolException
import com.theadidev.xync.protocol.Wire
import org.bouncycastle.crypto.InvalidCipherTextException
import java.io.DataInputStream
import java.io.OutputStream
import java.nio.ByteBuffer

/** Wire framing (PROTOCOL.md §3). Pure JVM. */
object Framing {
    const val MAX_FRAME = 1_048_576
    const val MAX_HANDSHAKE_FRAME = 16_384

    fun readFrame(input: DataInputStream, limit: Int = MAX_FRAME): ByteArray {
        val n = input.readInt()
        if (n < 0 || n > limit) throw ProtocolException("frame length $n exceeds $limit")
        return ByteArray(n).also { input.readFully(it) }
    }

    fun frame(body: ByteArray): ByteArray {
        if (body.size > MAX_FRAME) throw ProtocolException("frame too large")
        return ByteBuffer.allocate(4 + body.size).putInt(body.size).put(body).array()
    }

    fun encodeInner(msg: Msg, payload: ByteArray = EMPTY): ByteArray {
        val j = Wire.encode(msg)
        return ByteBuffer.allocate(4 + j.size + payload.size).putInt(j.size).put(j).put(payload).array()
    }

    fun decodeInner(body: ByteArray): Inbound {
        if (body.size < 4) throw ProtocolException("inner frame too short")
        val jlen = ByteBuffer.wrap(body, 0, 4).int
        if (jlen < 0 || 4 + jlen > body.size) throw ProtocolException("json length exceeds frame")
        val parsed = try {
            Wire.decode(body.copyOfRange(4, 4 + jlen))
        } catch (e: ProtocolException) {
            throw e
        } catch (e: Exception) {
            throw ProtocolException("bad json: ${e.message}")
        }
        val payload = body.copyOfRange(4 + jlen, body.size)
        if (payload.size != Wire.payloadSizeOf(parsed.obj)) throw ProtocolException("payload length mismatch")
        return Inbound(parsed.type, parsed.msg, payload)
    }

    val EMPTY = ByteArray(0)
}

class Inbound(val type: String, val msg: Msg?, val payload: ByteArray)

class DecryptException : Exception("decryption failed")

/** Encrypted channel over a connected stream pair. [send] is thread-safe; [receive] is single-reader. */
class SecureChannel(private val input: DataInputStream, private val output: OutputStream, keys: SessionKeys, isMac: Boolean) {
    private val tx = DirectionalCipher(if (isMac) keys.macToPhone else keys.phoneToMac)
    private val rx = DirectionalCipher(if (isMac) keys.phoneToMac else keys.macToPhone)
    private val writeLock = Any()
    var authenticated = false
        private set

    fun send(msg: Msg, payload: ByteArray = Framing.EMPTY) {
        synchronized(writeLock) {
            output.write(Framing.frame(tx.seal(Framing.encodeInner(msg, payload))))
            output.flush()
        }
    }

    fun receive(): Inbound {
        val body = Framing.readFrame(input)
        val inner = try {
            rx.open(body)
        } catch (e: InvalidCipherTextException) {
            if (!authenticated) peekPlainError(body)?.let { throw PeerErrorException(it) }
            throw DecryptException()
        }
        authenticated = true
        return Framing.decodeInner(inner)
    }

    private fun peekPlainError(body: ByteArray): String? = try {
        (Framing.decodeInner(body).msg as? ErrorMsg)?.code
    } catch (e: Exception) {
        null
    }
}

class PeerErrorException(val code: String) : Exception("peer error: $code")
class VersionMismatchException(val peerVersion: Int) : Exception("protocol version mismatch (peer $peerVersion, mine $PROTOCOL_VERSION)")
class HandshakeException(message: String) : Exception(message)

class HandshakeResult(val mine: Hello, val peer: Hello, val keys: SessionKeys, val channel: SecureChannel)

/**
 * Phone side of the handshake (PROTOCOL.md §4.2):
 * send hello.commit → receive Mac hello → send hello → check version → derive keys.
 */
class ClientHandshake(
    private val deviceId: String,
    private val name: String,
    private val identity: X25519KeyPair,
    private val protocolVersion: Int = PROTOCOL_VERSION,
) {
    fun run(input: DataInputStream, output: OutputStream): HandshakeResult {
        val eph = X25519KeyPair.generate()
        val mine = Hello(deviceId, name, "android", protocolVersion, b64(identity.pub), b64(eph.pub))
        sendPlain(output, HelloCommit(b64(SessionKeys.commit(mine))))
        val peer = when (val m = receivePlain(input)) {
            is Hello -> m
            is ErrorMsg -> throw PeerErrorException(m.code)
            else -> throw HandshakeException("expected hello, got ${m?.let { it::class.simpleName }}")
        }
        sendPlain(output, mine)
        if (peer.protocolVersion != protocolVersion) {
            runCatching { sendPlain(output, ErrorMsg("version_mismatch")) }
            throw VersionMismatchException(peer.protocolVersion)
        }
        if (peer.platform != "macos" || unb64(peer.identityPub).size != 32 || unb64(peer.ephemeralPub).size != 32) {
            runCatching { sendPlain(output, ErrorMsg("handshake_failed", "invalid hello")) }
            throw HandshakeException("invalid Mac hello")
        }
        val keys = SessionKeys.derive(mine, peer, identity.priv, eph.priv)
        return HandshakeResult(mine, peer, keys, SecureChannel(input, output, keys, isMac = false))
    }

    private fun sendPlain(out: OutputStream, msg: Msg) {
        out.write(Framing.frame(Framing.encodeInner(msg)))
        out.flush()
    }

    private fun receivePlain(input: DataInputStream): Msg? =
        Framing.decodeInner(Framing.readFrame(input, Framing.MAX_HANDSHAKE_FRAME)).msg
}
