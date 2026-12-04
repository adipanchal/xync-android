#!/usr/bin/env python3
"""Generate protocol/vectors/*.json from fixed keys (deterministic).

    tools/.venv/bin/python tools/gen_vectors.py          # (re)write the vector files
    tools/.venv/bin/python tools/gen_vectors.py --check  # verify files match the code

The Android and Mac unit tests consume these files; they must reproduce every value.
"""
from __future__ import annotations

import json
import sys

import xyncproto as bp

MAC_ID = "a7f3c2d1-5b6e-4f8a-9c0d-1e2f3a4b5c6d"
PHONE_ID = "3e9b1c7a-2d4f-4a6b-8c1e-5f7a9b0d2c4e"
# A second phone whose id sorts AFTER the Mac's, so both orderings are covered.
PHONE2_ID = "f1e2d3c4-b5a6-4978-8695-a4b3c2d1e0f9"


def seed_key(label: str) -> bp.KeyPair:
    return bp.KeyPair.from_private(bp.sha256(f"xync test vector: {label}".encode()))


KEYS = {
    "macIdentity": seed_key("mac identity"),
    "macEphemeral": seed_key("mac ephemeral 1"),
    "phoneIdentity": seed_key("phone identity"),
    "phoneEphemeral": seed_key("phone ephemeral 1"),
    "macEphemeral2": seed_key("mac ephemeral 2"),
    "phone2Identity": seed_key("phone2 identity"),
    "phone2Ephemeral": seed_key("phone2 ephemeral 1"),
}


def hello(device_id, name, platform, identity: bp.KeyPair, ephemeral: bp.KeyPair, msg_id, ts):
    return {
        "type": "hello", "id": msg_id, "ts": ts,
        "deviceId": device_id, "name": name, "platform": platform,
        "protocolVersion": bp.PROTOCOL_VERSION,
        "identityPub": bp.b64e(identity.pub), "ephemeralPub": bp.b64e(ephemeral.pub),
    }


QR_SECRET = bytes(range(0xA0, 0xB0))  # 16 bytes, fixed for the vectors


def handshake_case(name, mac_hello, mac_id_kp, mac_eph_kp, phone_hello, ph_id_kp, ph_eph_kp):
    mac_keys = bp.derive_session(mac_hello, phone_hello, mac_id_kp.priv, mac_eph_kp.priv)
    phone_keys = bp.derive_session(phone_hello, mac_hello, ph_id_kp.priv, ph_eph_kp.priv)
    assert mac_keys == phone_keys, "both sides must derive identical keys"
    k = mac_keys
    commit_msg = {"type": "hello.commit", "id": "00000000-0000-4000-8000-0000000000c1", "ts": phone_hello["ts"],
                  "commit": bp.b64e(bp.hello_commit(phone_hello))}
    return {
        "name": name,
        "mac": {"identityPriv": mac_id_kp.priv.hex(), "identityPub": mac_id_kp.pub.hex(),
                "ephemeralPriv": mac_eph_kp.priv.hex(), "ephemeralPub": mac_eph_kp.pub.hex(),
                "hello": mac_hello},
        "phone": {"identityPriv": ph_id_kp.priv.hex(), "identityPub": ph_id_kp.pub.hex(),
                  "ephemeralPriv": ph_eph_kp.priv.hex(), "ephemeralPub": ph_eph_kp.pub.hex(),
                  "hello": phone_hello},
        "expected": {
            "canonMac": bp.canon_hello(mac_hello).decode("utf-8"),
            "canonPhone": bp.canon_hello(phone_hello).decode("utf-8"),
            "canonMacHex": bp.canon_hello(mac_hello).hex(),
            "canonPhoneHex": bp.canon_hello(phone_hello).hex(),
            "commitHex": bp.hello_commit(phone_hello).hex(),
            "commitMessage": commit_msg,
            "transcriptInputHex": bp.transcript_input(mac_hello, phone_hello).hex(),
            "transcriptHex": k.transcript.hex(),
            "dhEphemeralHex": bp.x25519(mac_eph_kp.priv, ph_eph_kp.pub).hex(),
            "dhIdentityHex": bp.x25519(mac_id_kp.priv, ph_id_kp.pub).hex(),
            "ikmHex": k.ikm.hex(),
            "keyMacToPhoneHex": k.mac_to_phone.hex(),
            "keyPhoneToMacHex": k.phone_to_mac.hex(),
            "pairingCode": k.code,
            "qr": {
                "secretHex": QR_SECRET.hex(),
                "uri": bp.qr_uri(mac_hello["deviceId"], mac_hello["name"], mac_id_kp.pub, QR_SECRET, ["192.168.1.20:52100", "10.0.0.5:52100"]),
                "proof": bp.qr_proof(QR_SECRET, k.transcript),
            },
        },
    }


def build_handshake():
    mac_h1 = hello(MAC_ID, "Aditya's MacBook Pro", "macos", KEYS["macIdentity"], KEYS["macEphemeral"],
                   "6f1d2c3b-4a59-4687-9a1b-2c3d4e5f6a7b", 1764432000000)
    ph_h1 = hello(PHONE_ID, "Galaxy S24 Ultra", "android", KEYS["phoneIdentity"], KEYS["phoneEphemeral"],
                  "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d", 1764432000123)
    case1 = handshake_case("basic: phone id < mac id", mac_h1, KEYS["macIdentity"], KEYS["macEphemeral"],
                           ph_h1, KEYS["phoneIdentity"], KEYS["phoneEphemeral"])

    mac_h2 = hello(MAC_ID, "Aditya’s MacBook Pro / Studio", "macos", KEYS["macIdentity"], KEYS["macEphemeral2"],
                   "7a8b9c0d-1e2f-4a3b-8c4d-5e6f7a8b9c0d", 1764432100000)
    ph_h2 = hello(PHONE2_ID, "Ädi's \"Galaxy\" 📱\\Z Fold\t6", "android", KEYS["phone2Identity"],
                  KEYS["phone2Ephemeral"], "1b2c3d4e-5f6a-4b7c-9d8e-0f1a2b3c4d5e", 1764432100456)
    case2 = handshake_case("unicode names, escapes, phone id > mac id", mac_h2, KEYS["macIdentity"],
                           KEYS["macEphemeral2"], ph_h2, KEYS["phone2Identity"], KEYS["phone2Ephemeral"])
    return {
        "$comment": "Inputs (private keys, hellos) -> expected outputs. Keys are hex, hellos are as sent on the wire. See PROTOCOL.md §4.",
        "protocolVersion": bp.PROTOCOL_VERSION,
        "infoMacToPhone": bp.INFO_MAC_TO_PHONE.decode(),
        "infoPhoneToMac": bp.INFO_PHONE_TO_MAC.decode(),
        "cases": [case1, case2],
    }


def build_canonical():
    strings = [
        ("ascii", "Galaxy S24"),
        ("quote and backslash", 'a"b\\c'),
        ("slash is not escaped", "a/b"),
        ("short escapes", "\b\t\n\f\r"),
        ("other control chars use lowercase \\u00xx", "\u0000\u0001\u001f\u000b"),
        ("DEL is literal", "\u007f"),
        ("latin-1 literal", "Ädi café"),
        ("curly apostrophe literal", "Aditya’s Mac"),
        ("emoji (astral plane) literal", "📱🔥"),
        ("U+2028/U+2029 literal", "  "),
        ("ZWJ sequence literal", "👩‍💻"),
        ("RTL literal", "שלום"),
    ]
    string_cases = []
    for label, s in strings:
        c = bp.canon_string(s)
        string_cases.append({"name": label, "input": s, "inputUtf8Hex": s.encode("utf-8").hex(),
                             "canon": c, "canonUtf8Hex": c.encode("utf-8").hex()})
    hello_obj = {"type": "hello", "id": "11111111-2222-4333-8444-555555555555", "ts": 1,
                 "deviceId": PHONE_ID, "name": "Tab\there \"q\" / é 📱", "platform": "android",
                 "protocolVersion": 1, "identityPub": "AAAA", "ephemeralPub": "BBBB", "futureField": "ignored"}
    ch = bp.canon_hello(hello_obj)
    return {
        "$comment": "canon() string escaping and the canonical hello object. See PROTOCOL.md §4.4. Compare UTF-8 bytes, not strings.",
        "strings": string_cases,
        "hellos": [{"name": "type/id/ts/unknown fields are excluded; fixed key order",
                    "input": hello_obj, "canon": ch.decode("utf-8"), "canonUtf8Hex": ch.hex()}],
    }


def frame_vector(key: bytes, direction: str, counter: int, json_text: str, payload: bytes = b""):
    j = json_text.encode("utf-8")
    inner = len(j).to_bytes(4, "big") + j + payload
    c = bp.DirectionalCipher(key)
    c.counter = counter
    ct = c.seal(inner)
    msg, pl = bp.decode_inner(inner)
    assert pl == payload
    return {"direction": direction, "counter": counter, "nonceHex": bp.nonce_for(counter).hex(),
            "json": json_text, "message": msg, "payloadHex": payload.hex(),
            "innerHex": inner.hex(), "wireHex": bp.wire_frame(ct).hex()}


def build_frames(handshake):
    case = handshake["cases"][0]["expected"]
    k_mp = bytes.fromhex(case["keyMacToPhoneHex"])
    k_pm = bytes.fromhex(case["keyPhoneToMacHex"])
    frames = [
        frame_vector(k_pm, "phone->mac", 0,
                     '{"type":"sync.snapshot","id":"5d0c7a3e-8b1f-4e2a-9c6d-7f8e9a0b1c2d","ts":1764432000200,'
                     '"notifications":[],"dnd":{"on":false},"battery":{"level":81,"charging":true}}'),
        frame_vector(k_mp, "mac->phone", 0,
                     '{"type":"ping","id":"6c0c5a59-6f1e-4d1f-9a43-0e6f1f2a7b10","ts":1764432010000}'),
        frame_vector(k_pm, "phone->mac", 1,
                     '{"type":"pong","id":"7d1d6b6a-7a2f-4e2a-8b54-1f7a2a3b8c21","ts":1764432010050,'
                     '"refId":"6c0c5a59-6f1e-4d1f-9a43-0e6f1f2a7b10"}'),
        frame_vector(k_mp, "mac->phone", 1,
                     '{"type":"file.chunk","id":"8e2e7c7b-8b3a-4f3b-9c65-2a8b3b4c9d32","ts":1764432011000,'
                     '"fileId":"c0ffee00-1234-4abc-8def-001122334455","offset":0,"payloadSize":300}',
                     bytes(i % 251 for i in range(300))),
        frame_vector(k_mp, "mac->phone", 2**32 + 5,
                     '{"type":"clipboard","id":"9f3f8d8c-9c4b-4a4c-8d76-3b9c4c5d0e43","ts":1764432012000,'
                     '"text":"héllo 📋","hash":"' + bp.text_hash("héllo 📋") + '","origin":"' + MAC_ID + '"}'),
    ]
    good = frames[1]
    wire = bytearray(bytes.fromhex(good["wireHex"]))
    wire[10] ^= 0x01
    negative = [
        {"name": "tampered ciphertext (bit flipped) must fail", "direction": "mac->phone", "counter": 0,
         "wireHex": bytes(wire).hex()},
        {"name": "valid frame with wrong counter must fail", "direction": "mac->phone", "counter": 1,
         "wireHex": good["wireHex"]},
    ]
    return {
        "$comment": "Session keys from handshake.json case 0. wireHex = len:u32be || ciphertext||tag. innerHex = jsonLen:u32be || json || payload. See PROTOCOL.md §3, §4.6.",
        "keyMacToPhoneHex": k_mp.hex(),
        "keyPhoneToMacHex": k_pm.hex(),
        "frames": frames,
        "mustFail": negative,
    }


def build_all():
    hs = build_handshake()
    return {
        "handshake.json": hs,
        "canonical.json": build_canonical(),
        "frames.json": build_frames(hs),
    }


def dump(obj) -> str:
    return json.dumps(obj, ensure_ascii=False, indent=2) + "\n"


def main():
    check = "--check" in sys.argv
    bp.VECTORS_DIR.mkdir(parents=True, exist_ok=True)
    bad = 0
    for fname, obj in build_all().items():
        path = bp.VECTORS_DIR / fname
        text = dump(obj)
        if check:
            if not path.exists() or path.read_text() != text:
                print(f"MISMATCH {path.relative_to(bp.ROOT)} (run gen_vectors.py)")
                bad += 1
            else:
                print(f"ok {path.relative_to(bp.ROOT)}")
        else:
            path.write_text(text)
            print(f"wrote {path.relative_to(bp.ROOT)}")
    sys.exit(1 if bad else 0)


if __name__ == "__main__":
    main()
