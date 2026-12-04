package com.theadidev.xync

import com.theadidev.xync.connection.Framing
import com.theadidev.xync.crypto.Canon
import com.theadidev.xync.crypto.DirectionalCipher
import com.theadidev.xync.crypto.KeyAgreement
import com.theadidev.xync.crypto.SessionKeys
import com.theadidev.xync.crypto.X25519KeyPair
import com.theadidev.xync.crypto.b64
import com.theadidev.xync.crypto.hex
import com.theadidev.xync.crypto.sha256
import com.theadidev.xync.crypto.unb64
import com.theadidev.xync.protocol.Hello
import com.theadidev.xync.protocol.HelloCommit
import com.theadidev.xync.protocol.Msg
import com.theadidev.xync.protocol.Wire
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.bouncycastle.crypto.InvalidCipherTextException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/** Runs every fixture and vector from protocol/ (PROTOCOL.md §7). */
class ProtocolTest {
    private val protocolDir = File(System.getProperty("protocolDir") ?: "../protocol")
    private fun hexToBytes(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    private fun vector(name: String) = Json.parseToJsonElement(File(protocolDir, "vectors/$name").readText()).jsonObject
    private val JsonElement.str get() = jsonPrimitive.content
    private fun JsonObject.s(k: String) = this[k]!!.str
    private fun JsonObject.o(k: String) = this[k]!!.jsonObject

    @Test
    fun everyFixtureDecodesAndReencodesIdentically() {
        val files = File(protocolDir, "fixtures").listFiles { f -> f.extension == "json" }!!.sortedBy { it.name }
        assertTrue("fixtures found", files.size >= 42)
        val covered = mutableSetOf<String>()
        for (f in files) {
            val text = f.readText()
            val original = Json.parseToJsonElement(text)
            val parsed = Wire.decode(text)
            assertNotNull("${f.name}: type ${parsed.type} has no model", parsed.msg)
            val reencoded = Json.parseToJsonElement(Wire.encodeToString(parsed.msg!!))
            assertEquals("${f.name} round-trip", original, reencoded)
            covered += parsed.type
        }
        assertEquals("every known type has a fixture", Wire.knownTypes, covered)
        assertEquals(74, Wire.knownTypes.size)
    }

    @Test
    fun unknownTypeIsIgnoredNotFatal() {
        val p = Wire.decode("""{"type":"future.thing","id":"x","ts":1,"foo":2}""")
        assertEquals("future.thing", p.type)
        assertNull(p.msg)
        val ping = Wire.decode("""{"type":"ping","id":"6c0c5a59-6f1e-4d1f-9a43-0e6f1f2a7b10","ts":1,"extra":true}""")
        assertNotNull(ping.msg) // unknown fields ignored
    }

    @Test
    fun optionalFieldsAreOmittedNotNull() {
        val json = Wire.encodeToString(com.theadidev.xync.protocol.PairReject())
        assertTrue(json, !json.contains("null") && !json.contains("reason"))
    }

    @Test
    fun canonicalVectors() {
        val v = vector("canonical.json")
        for (c in v["strings"]!!.jsonArray.map { it.jsonObject }) {
            val input = String(hexToBytes(c.s("inputUtf8Hex")), Charsets.UTF_8)
            assertEquals(c.s("name"), c.s("canonUtf8Hex"), Canon.string(input).toByteArray(Charsets.UTF_8).hex())
        }
        for (c in v["hellos"]!!.jsonArray.map { it.jsonObject }) {
            val hello = Wire.decode(c.o("input").toString()).msg as Hello
            assertEquals(c.s("canonUtf8Hex"), Canon.hello(hello).hex())
        }
    }

    @Test
    fun handshakeVectors() {
        for (case in vector("handshake.json")["cases"]!!.jsonArray.map { it.jsonObject }) {
            val mac = case.o("mac"); val phone = case.o("phone"); val e = case.o("expected")
            val macHello = Wire.decode(mac.o("hello").toString()).msg as Hello
            val phoneHello = Wire.decode(phone.o("hello").toString()).msg as Hello
            assertEquals(mac.s("identityPub"), X25519KeyPair.fromPrivate(hexToBytes(mac.s("identityPriv"))).pub.hex())
            assertEquals(b64(hexToBytes(phone.s("ephemeralPub"))), phoneHello.ephemeralPub)
            assertEquals(e.s("canonMacHex"), Canon.hello(macHello).hex())
            assertEquals(e.s("canonPhoneHex"), Canon.hello(phoneHello).hex())
            assertEquals(e.s("commitHex"), SessionKeys.commit(phoneHello).hex())
            val commitMsg = Wire.decode(e.o("commitMessage").toString()).msg as HelloCommit
            assertEquals(e.s("commitHex"), unb64(commitMsg.commit).hex())
            assertEquals(e.s("transcriptInputHex"), Canon.transcriptInput(phoneHello, macHello).hex())
            for ((me, other, keys) in listOf(Triple(macHello, phoneHello, mac), Triple(phoneHello, macHello, phone))) {
                val k = SessionKeys.derive(me, other, hexToBytes(keys.s("identityPriv")), hexToBytes(keys.s("ephemeralPriv")))
                assertEquals(e.s("transcriptHex"), k.transcript.hex())
                assertEquals(e.s("ikmHex"), k.ikm.hex())
                assertEquals(e.s("keyMacToPhoneHex"), k.macToPhone.hex())
                assertEquals(e.s("keyPhoneToMacHex"), k.phoneToMac.hex())
                assertEquals(e.s("pairingCode"), k.code)
            }
            // QR pairing (§4.12)
            val qr = e.o("qr")
            val code = com.theadidev.xync.connection.QrPairing.parse(qr.s("uri"))!!
            assertEquals(macHello.deviceId, code.deviceId)
            assertEquals(macHello.name, code.name)
            assertEquals(qr.s("secretHex"), code.secret.hex())
            assertEquals(listOf(com.theadidev.xync.connection.HostPort("192.168.1.20", 52100), com.theadidev.xync.connection.HostPort("10.0.0.5", 52100)), code.addresses)
            assert(code.matches(macHello.deviceId, macHello.identityPub))
            assert(!code.matches(macHello.deviceId, phoneHello.identityPub))
            assertEquals(qr.s("proof"), code.proof(hexToBytes(e.s("transcriptHex"))))
        }
    }

    @Test
    fun qrRejectsBadCodes() {
        val good = "xync://pair?v=1&id=abc&n=My%20Mac&k=" + "A".repeat(43) + "&s=" + "A".repeat(22) + "&a=10.0.0.5:52100"
        assertEquals("My Mac", com.theadidev.xync.connection.QrPairing.parse(good)!!.name)
        for (bad in listOf(good.replace("xync://", "https://"), good.replace("v=1", "v=2"), good.replace("&s=" + "A".repeat(22), "&s=" + "A".repeat(20)),
                good.replace(":52100", ":0"), good.replace("&k=" + "A".repeat(43), "&k=" + "A".repeat(43) + "="), "hello")) {
            assertEquals(bad, null, com.theadidev.xync.connection.QrPairing.parse(bad))
        }
    }

    @Test
    fun frameVectors() {
        val v = vector("frames.json")
        val keys = mapOf("mac->phone" to hexToBytes(v.s("keyMacToPhoneHex")), "phone->mac" to hexToBytes(v.s("keyPhoneToMacHex")))
        for (f in v["frames"]!!.jsonArray.map { it.jsonObject }) {
            val key = keys[f.s("direction")]!!
            val inner = hexToBytes(f.s("innerHex"))
            val c = DirectionalCipher(key).apply { counter = f["counter"]!!.jsonPrimitive.long }
            assertEquals(f.s("wireHex"), Framing.frame(c.seal(inner)).hex())
            val d = DirectionalCipher(key).apply { counter = f["counter"]!!.jsonPrimitive.long }
            val wire = hexToBytes(f.s("wireHex"))
            val decoded = Framing.decodeInner(d.open(wire.copyOfRange(4, wire.size)))
            assertEquals(f.s("payloadHex"), decoded.payload.hex())
            assertEquals(f.o("message"), Json.parseToJsonElement(Wire.encodeToString(decoded.msg as Msg)))
        }
        for (bad in v["mustFail"]!!.jsonArray.map { it.jsonObject }) {
            val d = DirectionalCipher(keys[bad.s("direction")]!!).apply { counter = bad["counter"]!!.jsonPrimitive.int.toLong() }
            val wire = hexToBytes(bad.s("wireHex"))
            try {
                d.open(wire.copyOfRange(4, wire.size)); fail(bad.s("name"))
            } catch (_: InvalidCipherTextException) {
            }
        }
    }

    @Test
    fun bouncyCastleFallbackMatchesVectorsToo() {
        val v = vector("frames.json")
        val keys = mapOf("mac->phone" to hexToBytes(v.s("keyMacToPhoneHex")), "phone->mac" to hexToBytes(v.s("keyPhoneToMacHex")))
        for (f in v["frames"]!!.jsonArray.map { it.jsonObject }) {
            val c = DirectionalCipher(keys[f.s("direction")]!!, forceBouncyCastle = true).apply { counter = f["counter"]!!.jsonPrimitive.long }
            assertEquals(f.s("wireHex"), Framing.frame(c.seal(hexToBytes(f.s("innerHex")))).hex())
        }
    }

    @Test
    fun rfc7748AndLowOrderPoint() {
        val a = hexToBytes("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val bPub = hexToBytes("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f")
        assertEquals("4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742", KeyAgreement.x25519(a, bPub).hex())
        try {
            KeyAgreement.x25519(a, ByteArray(32)); fail("all-zero shared secret must be rejected")
        } catch (_: IllegalStateException) {
        }
        assertEquals(32, sha256(ByteArray(0)).size)
    }
}
