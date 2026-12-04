package com.theadidev.xync.connection

import java.net.URI
import java.net.URLDecoder
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pairing with the QR code the Mac shows (PROTOCOL.md §4.12). Pure JVM.
 *
 * `xync://pair?v=1&id=<macDeviceId>&n=<name>&k=<identityPub>&s=<secret>&a=<host:port>,…`
 */
class QrPairing(
    val deviceId: String,
    val name: String,
    /** The Mac's identity public key, 32 bytes. */
    val identityPub: ByteArray,
    /** 16 bytes; never leaves this phone. */
    val secret: ByteArray,
    val addresses: List<HostPort>,
) {
    /** The Mac this session reached is the one in the code: same deviceId and the same whole identity key. */
    fun matches(macDeviceId: String, macIdentityPubBase64: String): Boolean {
        val pub = runCatching { Base64.getDecoder().decode(macIdentityPubBase64) }.getOrNull() ?: return false
        return macDeviceId == deviceId && java.security.MessageDigest.isEqual(pub, identityPub)
    }

    fun proof(transcript: ByteArray): String = proof(secret, transcript)

    override fun toString() = "QrPairing($name, $deviceId, $addresses)"

    companion object {
        private val LABEL = "xync v2 qr-pair".toByteArray(Charsets.US_ASCII)

        /** base64(HMAC-SHA256(key = secret, data = "xync v2 qr-pair" || transcript)) */
        fun proof(secret: ByteArray, transcript: ByteArray): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret, "HmacSHA256"))
            mac.update(LABEL)
            return Base64.getEncoder().encodeToString(mac.doFinal(transcript))
        }

        fun looksLikeOne(text: String?) = text?.trim()?.startsWith("xync://pair", ignoreCase = true) == true

        /** Null if [text] isn't a valid Xync pairing code. */
        fun parse(text: String): QrPairing? = runCatching {
            val u = URI(text.trim())
            if (!u.scheme.equals("xync", ignoreCase = true) || u.authority != "pair") return null
            val q = (u.rawQuery ?: return null).split('&').filter { it.isNotEmpty() }.associate {
                val i = it.indexOf('=')
                if (i < 0) it to "" else it.substring(0, i) to it.substring(i + 1)
            }
            if (q["v"] != "1") return null
            val id = decode(q["id"] ?: return null).takeIf { it.isNotBlank() } ?: return null
            val name = decode(q["n"] ?: "")
            val k = b64url(q["k"] ?: return null)?.takeIf { it.size == 32 } ?: return null
            val s = b64url(q["s"] ?: return null)?.takeIf { it.size == 16 } ?: return null
            val addrs = (q["a"] ?: "").split(',').filter { it.isNotEmpty() }.map { a ->
                val c = a.lastIndexOf(':')
                require(c > 0) { "bad address" }
                val port = a.substring(c + 1).toInt()
                require(port in 1..65535) { "bad port" }
                HostPort(a.substring(0, c), port)
            }
            QrPairing(id, name, k, s, addrs)
        }.getOrNull()

        private fun decode(s: String) = URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")

        /** base64url without padding, canonical only. */
        private fun b64url(s: String): ByteArray? {
            if (!Regex("[A-Za-z0-9_-]*").matches(s)) return null
            val raw = runCatching { Base64.getUrlDecoder().decode(s) }.getOrNull() ?: return null
            return raw.takeIf { Base64.getUrlEncoder().withoutPadding().encodeToString(it) == s }
        }
    }
}
