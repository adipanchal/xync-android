package com.theadidev.xync.crypto

import com.theadidev.xync.protocol.Hello
import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** PROTOCOL.md §4: canonical hello, X25519, HKDF, ChaCha20-Poly1305. Pure JVM (unit-testable). */

val INFO_MAC_TO_PHONE = "xync v2 mac->phone".toByteArray(Charsets.US_ASCII)
val INFO_PHONE_TO_MAC = "xync v2 phone->mac".toByteArray(Charsets.US_ASCII)

fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
fun unb64(s: String): ByteArray = Base64.getDecoder().decode(s)
fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

object Canon {
    fun string(s: String): String {
        val o = StringBuilder("\"")
        for (ch in s) {
            when (ch) {
                '"' -> o.append("\\\"")
                '\\' -> o.append("\\\\")
                '\b' -> o.append("\\b")
                '\t' -> o.append("\\t")
                '\n' -> o.append("\\n")
                '\u000C' -> o.append("\\f")
                '\r' -> o.append("\\r")
                else -> if (ch.code < 0x20) o.append("\\u%04x".format(ch.code)) else o.append(ch)
            }
        }
        return o.append('"').toString()
    }

    /** Exactly six fields, alphabetical, no whitespace (§4.4). */
    fun hello(h: Hello): ByteArray {
        require(h.protocolVersion >= 0)
        val s = "{\"deviceId\":${string(h.deviceId)},\"ephemeralPub\":${string(h.ephemeralPub)}," +
            "\"identityPub\":${string(h.identityPub)},\"name\":${string(h.name)}," +
            "\"platform\":${string(h.platform)},\"protocolVersion\":${h.protocolVersion}}"
        return s.toByteArray(Charsets.UTF_8)
    }

    fun transcriptInput(a: Hello, b: Hello): ByteArray {
        val (low, high) = if (compareBytes(a.deviceId.toByteArray(), b.deviceId.toByteArray()) <= 0) a to b else b to a
        return "[".toByteArray() + hello(low) + ",".toByteArray() + hello(high) + "]".toByteArray()
    }

    private fun compareBytes(x: ByteArray, y: ByteArray): Int {
        for (i in 0 until minOf(x.size, y.size)) {
            val d = (x[i].toInt() and 0xff) - (y[i].toInt() and 0xff)
            if (d != 0) return d
        }
        return x.size - y.size
    }
}

class X25519KeyPair(val priv: ByteArray, val pub: ByteArray) {
    companion object {
        private val random = SecureRandom()

        fun generate(): X25519KeyPair {
            val k = X25519PrivateKeyParameters(random)
            return X25519KeyPair(k.encoded, k.generatePublicKey().encoded)
        }

        fun fromPrivate(priv: ByteArray): X25519KeyPair =
            X25519KeyPair(priv, X25519PrivateKeyParameters(priv, 0).generatePublicKey().encoded)
    }
}

object KeyAgreement {
    fun x25519(priv: ByteArray, pub: ByteArray): ByteArray {
        require(pub.size == 32) { "public key must be 32 bytes" }
        val a = X25519Agreement()
        a.init(X25519PrivateKeyParameters(priv, 0))
        val out = ByteArray(32)
        a.calculateAgreement(X25519PublicKeyParameters(pub, 0), out, 0) // throws on an all-zero result
        if (out.all { it == 0.toByte() }) throw IllegalStateException("X25519 produced all-zero output")
        return out
    }

    fun hkdf32(ikm: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
        val g = HKDFBytesGenerator(SHA256Digest())
        g.init(HKDFParameters(ikm, salt, info))
        return ByteArray(32).also { g.generateBytes(it, 0, 32) }
    }
}

class SessionKeys(val transcript: ByteArray, val ikm: ByteArray, val macToPhone: ByteArray, val phoneToMac: ByteArray) {
    /** 6-digit pairing code (§4.8). */
    val code: String
        get() {
            val v = ((transcript[0].toLong() and 0xff) shl 24) or ((transcript[1].toLong() and 0xff) shl 16) or
                ((transcript[2].toLong() and 0xff) shl 8) or (transcript[3].toLong() and 0xff)
            return "%06d".format(v % 1_000_000)
        }

    companion object {
        fun derive(mine: Hello, peer: Hello, myIdentityPriv: ByteArray, myEphemeralPriv: ByteArray): SessionKeys {
            val dhEph = KeyAgreement.x25519(myEphemeralPriv, unb64(peer.ephemeralPub))
            val dhId = KeyAgreement.x25519(myIdentityPriv, unb64(peer.identityPub))
            val ikm = dhEph + dhId
            val t = sha256(Canon.transcriptInput(mine, peer))
            return SessionKeys(t, ikm, KeyAgreement.hkdf32(ikm, t, INFO_MAC_TO_PHONE), KeyAgreement.hkdf32(ikm, t, INFO_PHONE_TO_MAC))
        }

        fun commit(hello: Hello): ByteArray = sha256(Canon.hello(hello))
    }
}

/**
 * One direction of the AEAD channel: nonce = 0x00000000 || counter (u64 BE), counter starts at 0.
 * Uses the platform ChaCha20-Poly1305 (Conscrypt/BoringSSL on Android, SunJCE on the JVM): same
 * RFC 8439 output as BouncyCastle (the shared vectors prove it) but 15-50x faster, which matters
 * for file transfers running on a background CPU core. BouncyCastle remains the fallback.
 */
class DirectionalCipher(private val key: ByteArray, forceBouncyCastle: Boolean = false) {
    var counter: Long = 0
    private val platformKey = javax.crypto.spec.SecretKeySpec(key, "ChaCha20")
    private val platform: Boolean = !forceBouncyCastle && runCatching { javax.crypto.Cipher.getInstance(TRANSFORMATION) }.isSuccess

    private fun nonce(c: Long): ByteArray {
        val n = ByteArray(12)
        for (i in 0 until 8) n[11 - i] = (c ushr (8 * i)).toByte()
        return n
    }

    private fun run(encrypt: Boolean, input: ByteArray): ByteArray {
        val out = if (platform) runPlatform(encrypt, input) else runBouncyCastle(encrypt, input)
        counter++
        return out
    }

    private fun runPlatform(encrypt: Boolean, input: ByteArray): ByteArray {
        val c = javax.crypto.Cipher.getInstance(TRANSFORMATION)
        c.init(if (encrypt) javax.crypto.Cipher.ENCRYPT_MODE else javax.crypto.Cipher.DECRYPT_MODE, platformKey,
            javax.crypto.spec.IvParameterSpec(nonce(counter)))
        return try {
            c.doFinal(input)
        } catch (e: javax.crypto.AEADBadTagException) {
            throw InvalidCipherTextException("bad tag")
        }
    }

    private fun runBouncyCastle(encrypt: Boolean, input: ByteArray): ByteArray {
        val c = ChaCha20Poly1305()
        c.init(encrypt, AEADParameters(KeyParameter(key), 128, nonce(counter)))
        val out = ByteArray(c.getOutputSize(input.size))
        var n = c.processBytes(input, 0, input.size, out, 0)
        n += c.doFinal(out, n) // throws InvalidCipherTextException on a bad tag
        return if (n == out.size) out else out.copyOf(n)
    }

    fun seal(plaintext: ByteArray): ByteArray = run(true, plaintext)
    fun open(ciphertext: ByteArray): ByteArray = run(false, ciphertext)

    private companion object {
        const val TRANSFORMATION = "ChaCha20-Poly1305"
    }
}
