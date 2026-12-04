#!/usr/bin/env python3
"""Tests for the reference implementation, the vectors, the fixtures and fakepeer.

    tools/.venv/bin/python -m unittest discover -s tools -v
"""
from __future__ import annotations

import asyncio
import json
import unittest
from pathlib import Path

from cryptography.exceptions import InvalidTag

import xyncproto as bp
import fakepeer


def load_vector(name):
    return json.loads((bp.VECTORS_DIR / name).read_text())


# ---------------------------------------------------------------------------
# primitives vs RFC test vectors (proves the Python reference itself is right)
# ---------------------------------------------------------------------------

class TestPrimitives(unittest.TestCase):
    def test_x25519_rfc7748(self):
        a = bytes.fromhex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        b_pub = bytes.fromhex("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f")
        self.assertEqual(bp.x25519(a, b_pub).hex(),
                         "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742")
        self.assertEqual(bp.KeyPair.from_private(a).pub.hex(),
                         "8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a")

    def test_x25519_rejects_low_order_point(self):
        with self.assertRaises(ValueError):
            bp.x25519(bytes(range(32)), bytes(32))

    def test_hkdf_rfc5869_case1(self):
        from cryptography.hazmat.primitives import hashes
        from cryptography.hazmat.primitives.kdf.hkdf import HKDF
        okm = HKDF(hashes.SHA256(), 42, bytes.fromhex("000102030405060708090a0b0c"),
                   bytes.fromhex("f0f1f2f3f4f5f6f7f8f9")).derive(bytes([0x0b] * 22))
        self.assertEqual(okm.hex(), "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865")

    def test_chacha20poly1305_rfc8439(self):
        from cryptography.hazmat.primitives.ciphers.aead import ChaCha20Poly1305
        key = bytes.fromhex("808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f")
        nonce = bytes.fromhex("070000004041424344454647")
        aad = bytes.fromhex("50515253c0c1c2c3c4c5c6c7")
        pt = b"Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it."
        ct = ChaCha20Poly1305(key).encrypt(nonce, pt, aad)
        self.assertEqual(ct[-16:].hex(), "1ae10b594f09e26a7e902ecbd0600691")

    def test_nonce_layout(self):
        self.assertEqual(bp.nonce_for(0).hex(), "000000000000000000000000")
        self.assertEqual(bp.nonce_for(1).hex(), "000000000000000000000001")
        self.assertEqual(bp.nonce_for(2**32 + 5).hex(), "000000000000000100000005")


# ---------------------------------------------------------------------------
# vectors: recompute every output from the inputs in the files
# ---------------------------------------------------------------------------

class TestVectors(unittest.TestCase):
    def test_canonical_strings(self):
        v = load_vector("canonical.json")
        for case in v["strings"]:
            s = bytes.fromhex(case["inputUtf8Hex"]).decode("utf-8")
            self.assertEqual(s, case["input"], case["name"])
            self.assertEqual(bp.canon_string(s).encode().hex(), case["canonUtf8Hex"], case["name"])
        for case in v["hellos"]:
            self.assertEqual(bp.canon_hello(case["input"]).hex(), case["canonUtf8Hex"])

    def test_handshake(self):
        v = load_vector("handshake.json")
        for case in v["cases"]:
            mac, ph, exp = case["mac"], case["phone"], case["expected"]
            mac_id = bp.KeyPair.from_private(bytes.fromhex(mac["identityPriv"]))
            ph_id = bp.KeyPair.from_private(bytes.fromhex(ph["identityPriv"]))
            self.assertEqual(bp.b64e(mac_id.pub), mac["hello"]["identityPub"])
            self.assertEqual(bp.b64e(ph_id.pub), ph["hello"]["identityPub"])
            self.assertEqual(bp.canon_hello(mac["hello"]).hex(), exp["canonMacHex"])
            self.assertEqual(bp.canon_hello(ph["hello"]).hex(), exp["canonPhoneHex"])
            self.assertEqual(bp.hello_commit(ph["hello"]).hex(), exp["commitHex"])
            self.assertEqual(bp.b64d(exp["commitMessage"]["commit"]).hex(), exp["commitHex"])
            self.assertEqual(bp.transcript_input(ph["hello"], mac["hello"]).hex(), exp["transcriptInputHex"])
            for me, peer, idk, ephk in ((mac["hello"], ph["hello"], mac["identityPriv"], mac["ephemeralPriv"]),
                                        (ph["hello"], mac["hello"], ph["identityPriv"], ph["ephemeralPriv"])):
                k = bp.derive_session(me, peer, bytes.fromhex(idk), bytes.fromhex(ephk))
                self.assertEqual(k.transcript.hex(), exp["transcriptHex"])
                self.assertEqual(k.ikm.hex(), exp["ikmHex"])
                self.assertEqual(k.ikm[:32].hex(), exp["dhEphemeralHex"])
                self.assertEqual(k.ikm[32:].hex(), exp["dhIdentityHex"])
                self.assertEqual(k.mac_to_phone.hex(), exp["keyMacToPhoneHex"])
                self.assertEqual(k.phone_to_mac.hex(), exp["keyPhoneToMacHex"])
                self.assertEqual(k.code, exp["pairingCode"])
                self.assertEqual(len(k.code), 6)
            # QR pairing (§4.12)
            qr = exp["qr"]
            secret = bytes.fromhex(qr["secretHex"])
            self.assertEqual(bp.qr_proof(secret, bytes.fromhex(exp["transcriptHex"])), qr["proof"])
            q = bp.parse_qr(qr["uri"])
            self.assertEqual((q.device_id, q.name, q.identity_pub, q.secret),
                             (mac["hello"]["deviceId"], mac["hello"]["name"], mac_id.pub, secret))
            self.assertEqual(bp.qr_uri(q.device_id, q.name, q.identity_pub, q.secret, [f"{h}:{p}" for h, p in q.addresses]), qr["uri"])

    def test_parse_qr_rejects_bad_input(self):
        good = bp.qr_uri(bp.new_id(), "Mac", bytes(32), bytes(16), ["10.0.0.5:52100"])
        bp.parse_qr(good)
        for bad in (good.replace("xync://", "https://"), good.replace("v=1", "v=2"),
                    good.replace("&s=" + bp.b64url(bytes(16)), "&s=" + bp.b64url(bytes(15))),
                    good.replace("10.0.0.5:52100", "10.0.0.5:0"), good.replace(bp.b64url(bytes(32)), bp.b64url(bytes(32)) + "=")):
            with self.assertRaises((ValueError, KeyError), msg=bad):
                bp.parse_qr(bad)

    def test_frames(self):
        v = load_vector("frames.json")
        keys = {"mac->phone": bytes.fromhex(v["keyMacToPhoneHex"]), "phone->mac": bytes.fromhex(v["keyPhoneToMacHex"])}
        for f in v["frames"]:
            inner = bytes.fromhex(f["innerHex"])
            j = f["json"].encode()
            self.assertEqual(inner, len(j).to_bytes(4, "big") + j + bytes.fromhex(f["payloadHex"]))
            c = bp.DirectionalCipher(keys[f["direction"]])
            c.counter = f["counter"]
            self.assertEqual(bp.wire_frame(c.seal(inner)).hex(), f["wireHex"])
            d = bp.DirectionalCipher(keys[f["direction"]])
            d.counter = f["counter"]
            wire = bytes.fromhex(f["wireHex"])
            self.assertEqual(int.from_bytes(wire[:4], "big"), len(wire) - 4)
            msg, payload = bp.decode_inner(d.open(wire[4:]))
            self.assertEqual(msg, f["message"])
            self.assertEqual(payload.hex(), f["payloadHex"])
        for bad in v["mustFail"]:
            d = bp.DirectionalCipher(keys[bad["direction"]])
            d.counter = bad["counter"]
            with self.assertRaises(InvalidTag, msg=bad["name"]):
                d.open(bytes.fromhex(bad["wireHex"])[4:])

    def test_framing_errors(self):
        with self.assertRaises(bp.ProtocolError):
            bp.decode_inner(b"\x00\x00\x00\x05{}")                       # json length past end
        with self.assertRaises(bp.ProtocolError):
            bp.decode_inner(bp.encode_inner({"type": "ping"}) + b"x")    # bytes without payloadSize
        with self.assertRaises(ValueError):
            bp.encode_inner({"type": "file.chunk", "payloadSize": 3}, b"ab")


# ---------------------------------------------------------------------------
# fixtures
# ---------------------------------------------------------------------------

class TestFixtures(unittest.TestCase):
    def test_every_fixture_valid_and_roundtrips(self):
        for name, msg in bp.load_fixtures().items():
            with self.subTest(fixture=name):
                self.assertEqual(bp.validate_message(msg, strict=True), [])
                self.assertEqual(json.loads(bp.json_bytes(msg)), msg)
                inner = bp.encode_inner(msg, bytes(msg.get("payloadSize", 0)))
                self.assertEqual(bp.decode_inner(inner)[0], msg)

    def test_every_type_has_fixture(self):
        covered = {m["type"] for m in bp.load_fixtures().values()}
        self.assertEqual(set(bp.load_schema()["messages"]) - covered, set())

    def test_validator_catches_problems(self):
        good = bp.load_fixtures()["notif.posted"]
        self.assertTrue(bp.validate_message({**good, "canReply": "yes"}))
        self.assertTrue(bp.validate_message({**good, "title": None}))
        self.assertTrue(bp.validate_message({k: v for k, v in good.items() if k != "key"}))
        self.assertTrue(bp.validate_message({**good, "extra": 1}, strict=True))
        self.assertFalse(bp.validate_message({**good, "extra": 1}, strict=False))
        self.assertTrue(bp.validate_message({**good, "id": "6C0C5A59-6F1E-4D1F-9A43-0E6F1F2A7B10"}))
        clip = bp.load_fixtures()["clipboard"]
        self.assertTrue(bp.validate_message({**clip, "text": "changed"}))


# ---------------------------------------------------------------------------
# end to end: fakepeer mac <-> fakepeer phone over localhost
# ---------------------------------------------------------------------------

def peer(*argv):
    return fakepeer.Peer(fakepeer.parse_args(
        ["--ephemeral", "--no-beacon", "--no-bonjour", "--quiet", *argv]))


async def wait_for(p: fakepeer.Peer, kind: str, timeout: float = 8.0, pred=lambda d: True):
    async def loop():
        while True:
            k, d = await p.events.get()
            if k == kind and pred(d):
                return d
    return await asyncio.wait_for(loop(), timeout)


async def raw_phone(port: int, identity: bp.KeyPair, device_id: str, bad_commit=False):
    """Hand-rolled phone handshake (no fakepeer code), to poke at the Mac."""
    reader, writer = await asyncio.open_connection("127.0.0.1", port)
    eph = bp.KeyPair.generate()
    hello = bp.make_msg("hello", deviceId=device_id, name="raw", platform="android", protocolVersion=1,
                        identityPub=bp.b64e(identity.pub), ephemeralPub=bp.b64e(eph.pub))
    commit = bp.hello_commit(dict(hello, name="something else") if bad_commit else hello)
    writer.write(bp.wire_frame(bp.encode_inner(bp.make_msg("hello.commit", commit=bp.b64e(commit)))))
    mac_hello, _ = bp.decode_inner(await bp.read_frame(reader))
    writer.write(bp.wire_frame(bp.encode_inner(hello)))
    await writer.drain()
    keys = bp.derive_session(hello, mac_hello, identity.priv, eph.priv)
    return reader, writer, keys


class TestEndToEnd(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.mac = peer("--as", "mac", "--port", "0", "--pair", "--auto-confirm", "--name", "Test Mac")
        await self.mac.start()
        self.port = self.mac.port
        self.phone = peer("--as", "phone", "--connect", f"127.0.0.1:{self.port}", "--auto-confirm", "--name", "Test Phone")
        self.extra = []

    async def asyncTearDown(self):
        for p in [self.phone, self.mac, *self.extra]:
            await p.stop()

    async def pair(self):
        await self.phone.start()
        code_m, code_p = await asyncio.gather(wait_for(self.mac, "code"), wait_for(self.phone, "code"))
        self.assertEqual(code_m, code_p)
        await asyncio.gather(wait_for(self.mac, "connected"), wait_for(self.phone, "connected"))

    async def test_pair_reconnect_queue_dedupe(self):
        await self.pair()
        self.assertEqual(self.mac.store.peers[0]["deviceId"], self.phone.store.device_id)
        self.assertEqual(self.phone.store.peers[0]["deviceId"], self.mac.store.device_id)
        self.assertFalse(self.mac.pairing_mode)
        await wait_for(self.mac, "rx", pred=lambda m: m["type"] == "sync.snapshot")

        # drop -> phone reconnects by itself, no pairing again
        await self.phone.active.close("test drop")
        # while offline, the Mac queues an action
        reply = self.mac.build_from_fixture("notif.reply", {})[0]
        await self.mac.send_message(reply)
        self.assertIn(reply["id"], self.mac.queue)
        await wait_for(self.mac, "connected")
        ack = await wait_for(self.mac, "ack", pred=lambda a: a["refId"] == reply["id"])
        self.assertTrue(ack["ok"])
        self.assertEqual(len(self.mac.sessions), 1)

        # the phone got the snapshot before the queued action
        types = [m["type"] for m in self.phone.processed]
        last_snapshot = len(types) - 1 - types[::-1].index("sync.snapshot")
        self.assertLess(last_snapshot, types.index("notif.reply"))

        # duplicate (same id) is not processed twice, but the ack is re-sent
        await self.mac.active.send(reply)
        await asyncio.sleep(0.3)
        self.assertEqual(sum(1 for m in self.phone.processed if m["id"] == reply["id"]), 1)
        acks = [m for m in self.mac.processed if m["type"] == "ack" and m["refId"] == reply["id"]]
        self.assertEqual(len(acks), 2)

    async def test_ttl_expiry_marks_failed(self):
        await self.pair()
        self.phone.args.ack = "none"
        msg = self.mac.build_from_fixture("call.action", {})[0]
        msg["ts"] -= 9_500    # 10 s TTL: expires within ~1 s
        await self.mac.send_message(msg)
        mid, reason = await wait_for(self.mac, "failed", timeout=4)
        self.assertEqual((mid, reason), (msg["id"], "expired"))

    async def test_unknown_phone_rejected_when_not_pairing(self):
        await self.pair()
        stranger = peer("--as", "phone", "--connect", f"127.0.0.1:{self.port}")
        self.extra.append(stranger)
        await stranger.start()
        reason = await wait_for(stranger, "closed")
        self.assertIn("not_paired", reason)
        self.assertEqual(len(self.mac.store.peers), 1)
        # a rejected phone must back off (1 s, 2 s, ...) instead of retrying every second
        closes = 1
        loop = asyncio.get_running_loop()
        deadline = loop.time() + 4.5
        while (left := deadline - loop.time()) > 0:
            try:
                await wait_for(stranger, "closed", timeout=left)
                closes += 1
            except asyncio.TimeoutError:
                break
        self.assertLessEqual(closes, 3)

    def qr_for_mac(self, secret: bytes | None = None) -> str:
        m = self.mac
        return bp.qr_uri(m.store.device_id, m.store.name, m.store.identity.pub,
                         secret or m.qr_secret, [f"127.0.0.1:{self.port}"])

    async def test_qr_pairing_needs_no_code(self):
        self.mac.args.auto_confirm = False          # only the QR proof may confirm
        await wait_for(self.mac, "qr")
        phone = peer("--as", "phone", "--qr", self.qr_for_mac(), "--name", "QR Phone")
        self.extra.append(phone)
        await phone.start()
        await asyncio.gather(wait_for(self.mac, "connected"), wait_for(phone, "connected"))
        self.assertEqual(self.mac.store.peers[0]["deviceId"], phone.store.device_id)
        self.assertEqual(phone.store.peers[0]["deviceId"], self.mac.store.device_id)
        self.assertIsNone(self.mac.qr_secret)       # used once
        self.assertFalse(any(k == "code" for k, _ in list(phone.events._queue)))

    async def test_qr_wrong_secret_rejected(self):
        self.mac.args.auto_confirm = False
        phone = peer("--as", "phone", "--qr", self.qr_for_mac(secret=bytes(16)))
        self.extra.append(phone)
        await phone.start()
        reason = await wait_for(phone, "closed")
        self.assertEqual(reason, "qr_invalid")
        self.assertEqual(self.mac.store.peers, [])

    async def test_qr_expired_when_mac_not_pairing(self):
        uri = self.qr_for_mac()
        await self.pair()                           # pairing mode ends; the QR's secret is gone
        phone = peer("--as", "phone", "--qr", uri)
        self.extra.append(phone)
        await phone.start()
        reason = await wait_for(phone, "closed")
        self.assertIn("not_paired", reason)
        self.assertEqual(len(self.mac.store.peers), 1)

    async def test_qr_from_another_mac_refused(self):
        other = bp.qr_uri(self.mac.store.device_id, "Fake", bp.KeyPair.generate().pub, bytes(16), [f"127.0.0.1:{self.port}"])
        phone = peer("--as", "phone", "--qr", other)
        self.extra.append(phone)
        await phone.start()
        reason = await wait_for(phone, "closed")
        self.assertEqual(reason, "qr_mismatch")
        self.assertEqual(self.mac.store.peers, [])

    async def test_version_mismatch(self):
        old = peer("--as", "phone", "--connect", f"127.0.0.1:{self.port}", "--protocol-version", "2")
        self.extra.append(old)
        await old.start()
        await asyncio.gather(wait_for(old, "version_mismatch"), wait_for(self.mac, "version_mismatch"))

    async def test_commit_mismatch_rejected(self):
        reader, writer, _ = await raw_phone(self.port, bp.KeyPair.generate(), bp.new_id(), bad_commit=True)
        msg, _ = bp.decode_inner(await bp.read_frame(reader))
        self.assertEqual((msg["type"], msg["code"]), ("error", "handshake_failed"))
        writer.close()

    async def test_bad_ciphertext_closes_and_new_connection_replaces_old(self):
        await self.pair()
        ident, did = self.phone.store.identity, self.phone.store.device_id

        # garbage after the handshake -> Mac closes
        reader, writer, _ = await raw_phone(self.port, ident, did)
        writer.write(bp.wire_frame(b"\x00" * 64))
        await writer.drain()
        with self.assertRaises((asyncio.IncompleteReadError, ConnectionError)):
            while True:
                await bp.read_frame(reader)
        writer.close()
        self.assertIn(did, self.mac.sessions)          # the real phone is untouched

        # a valid second connection for the same device replaces the first one
        reader, writer, keys = await raw_phone(self.port, ident, did)
        tx = bp.DirectionalCipher(keys.phone_to_mac)
        writer.write(bp.wire_frame(tx.seal(bp.encode_inner(bp.make_msg("sync.snapshot", notifications=[], dnd={"on": False})))))
        await writer.drain()
        reason = await wait_for(self.phone, "closed")
        self.assertIn("replaced", reason)
        writer.close()

    async def test_clipboard_catchup_on_reconnect(self):
        await self.pair()
        await self.phone.active.close("drop")
        # the Mac copies something while the phone is away
        self.phone.args.ack = "ok"
        clip, _ = self.mac.build_from_fixture("clipboard", {"text": "copied while offline"})
        self.mac.last_clipboard = {"hash": clip["hash"], "ts": clip["ts"], "text": clip["text"]}
        await wait_for(self.phone, "rx", pred=lambda m: m["type"] == "clipboard")
        self.assertEqual(self.phone.last_clipboard["text"], "copied while offline")


class TestFileTransfer(unittest.IsolatedAsyncioTestCase):
    """Both directions, with a dropped connection mid-transfer -> resume -> identical bytes."""

    async def asyncSetUp(self):
        import tempfile
        self.tmp = tempfile.TemporaryDirectory()
        base = Path(self.tmp.name)
        self.mac = peer("--as", "mac", "--port", "0", "--pair", "--auto-confirm", "--files-dir", str(base / "mac"),
                        "--drop-after-chunks", "3")
        await self.mac.start()
        self.phone = peer("--as", "phone", "--connect", f"127.0.0.1:{self.mac.port}", "--auto-confirm",
                          "--files-dir", str(base / "phone"), "--drop-after-chunks", "3")
        await self.phone.start()
        await asyncio.gather(wait_for(self.mac, "connected"), wait_for(self.phone, "connected"))
        self.base = base

    async def asyncTearDown(self):
        await self.phone.stop()
        await self.mac.stop()
        self.tmp.cleanup()

    async def roundtrip(self, sender, receiver, name):
        import os
        data = os.urandom(10 * 256 * 1024 + 12345)      # 11 chunks, last one partial
        src = self.base / name
        src.write_bytes(data)
        await sender.files.sendfile(str(src))
        path = await wait_for(receiver, "file_received", timeout=20)
        await wait_for(sender, "file_sent", timeout=10)
        self.assertEqual(Path(path).read_bytes(), data)
        self.assertEqual(Path(path).name, name)
        self.assertTrue(sender.files.dropped or receiver.files.dropped, "the connection was dropped mid-transfer")

    async def test_phone_to_mac_with_resume(self):
        await self.roundtrip(self.phone, self.mac, "holiday.jpg")

    async def test_mac_to_phone_with_resume(self):
        await self.roundtrip(self.mac, self.phone, "report.pdf")

    async def test_sanitize(self):
        import filetransfer
        self.assertEqual(filetransfer.sanitize("../../etc/passwd"), "etcpasswd")
        self.assertEqual(filetransfer.sanitize("..."), "file")
        self.assertEqual(filetransfer.sanitize("a\nb:c/d.txt"), "abcd.txt")


if __name__ == "__main__":
    unittest.main()
