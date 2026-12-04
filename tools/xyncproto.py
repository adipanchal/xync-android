"""Reference implementation of the Xync protocol (protocol/PROTOCOL.md).

Shared by tools/fakepeer.py, tools/gen_vectors.py, tools/check_protocol.py and the tests.
Keep this file in lockstep with PROTOCOL.md; it is the executable form of the spec.
"""
from __future__ import annotations

import base64
import hashlib
import hmac
import json
import re
import struct
import time
import urllib.parse
import uuid
from dataclasses import dataclass
from pathlib import Path

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey, X25519PublicKey
from cryptography.hazmat.primitives.ciphers.aead import ChaCha20Poly1305
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

ROOT = Path(__file__).resolve().parent.parent
PROTOCOL_DIR = ROOT / "protocol"
FIXTURES_DIR = PROTOCOL_DIR / "fixtures"
VECTORS_DIR = PROTOCOL_DIR / "vectors"
SCHEMA_PATH = PROTOCOL_DIR / "schema.json"

PROTOCOL_VERSION = 1
BEACON_FORMAT = 1
TCP_PORT = 52100
BEACON_PORT = 52101
SERVICE_TYPE = "_xync._tcp"

MAX_FRAME = 1_048_576          # max wire-frame body length
MAX_HANDSHAKE_FRAME = 16_384   # max plaintext body before keys exist
TAG_LEN = 16
FILE_CHUNK = 256 * 1024

HANDSHAKE_TIMEOUT = 10.0
PING_IDLE = 10.0
SILENCE_TIMEOUT = 30.0
PAIRING_TIMEOUT = 120.0
DEDUPE_SIZE = 1000

INFO_MAC_TO_PHONE = b"xync v2 mac->phone"
INFO_PHONE_TO_MAC = b"xync v2 phone->mac"

CANON_FIELDS = ("deviceId", "ephemeralPub", "identityPub", "name", "platform", "protocolVersion")

UUID_RE = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
HEX256_RE = re.compile(r"^[0-9a-f]{64}$")


class ProtocolError(Exception):
    """Violation of the framing/handshake rules: the connection must be closed."""


# ---------------------------------------------------------------------------
# small helpers
# ---------------------------------------------------------------------------

def b64e(b: bytes) -> str:
    return base64.b64encode(b).decode("ascii")


def b64d(s: str) -> bytes:
    raw = base64.b64decode(s, validate=True)
    if b64e(raw) != s:
        raise ValueError("non-canonical base64")
    return raw


def now_ms() -> int:
    return int(time.time() * 1000)


def new_id() -> str:
    return str(uuid.uuid4())


def sha256(b: bytes) -> bytes:
    return hashlib.sha256(b).digest()


def text_hash(text: str) -> str:
    """`hash` field of a clipboard message: hex SHA-256 of the UTF-8 text."""
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def json_bytes(obj) -> bytes:
    """Wire JSON (not canonical; any valid JSON is fine on the wire)."""
    return json.dumps(obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8")


def make_msg(type_: str, **fields) -> dict:
    msg = {"type": type_, "id": new_id(), "ts": now_ms()}
    msg.update({k: v for k, v in fields.items() if v is not None})
    return msg


# ---------------------------------------------------------------------------
# canonical hello (PROTOCOL.md §4.4)
# ---------------------------------------------------------------------------

_SHORT_ESCAPES = {'"': '\\"', "\\": "\\\\", "\b": "\\b", "\t": "\\t", "\n": "\\n", "\f": "\\f", "\r": "\\r"}


def canon_string(s: str) -> str:
    out = ['"']
    for ch in s:
        if ch in _SHORT_ESCAPES:
            out.append(_SHORT_ESCAPES[ch])
        elif ord(ch) < 0x20:
            out.append("\\u%04x" % ord(ch))
        elif 0xD800 <= ord(ch) <= 0xDFFF:
            raise ValueError("lone surrogate in string")
        else:
            out.append(ch)
    out.append('"')
    return "".join(out)


def canon_int(n: int) -> str:
    if isinstance(n, bool) or not isinstance(n, int) or n < 0:
        raise ValueError("canonical int must be a non-negative integer")
    return str(n)


def canon_hello(hello: dict) -> bytes:
    parts = []
    for k in CANON_FIELDS:
        v = hello[k]
        parts.append(canon_string(k) + ":" + (canon_int(v) if k == "protocolVersion" else canon_string(v)))
    return ("{" + ",".join(parts) + "}").encode("utf-8")


def hello_commit(hello: dict) -> bytes:
    return sha256(canon_hello(hello))


def transcript_input(hello_a: dict, hello_b: dict) -> bytes:
    low, high = sorted([hello_a, hello_b], key=lambda h: h["deviceId"].encode("utf-8"))
    return b"[" + canon_hello(low) + b"," + canon_hello(high) + b"]"


def transcript_hash(hello_a: dict, hello_b: dict) -> bytes:
    return sha256(transcript_input(hello_a, hello_b))


def pairing_code(transcript: bytes) -> str:
    return "%06d" % (struct.unpack(">I", transcript[:4])[0] % 1_000_000)


# ---------------------------------------------------------------------------
# QR pairing (§4.12)
# ---------------------------------------------------------------------------

QR_PROOF_LABEL = b"xync v2 qr-pair"


def b64url(b: bytes) -> str:
    return base64.urlsafe_b64encode(b).decode("ascii").rstrip("=")


def b64url_d(s: str) -> bytes:
    if not re.fullmatch(r"[A-Za-z0-9_-]*", s):
        raise ValueError("not base64url")
    raw = base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))
    if b64url(raw) != s:
        raise ValueError("non-canonical base64url")
    return raw


def qr_proof(secret: bytes, transcript: bytes) -> str:
    """base64(HMAC-SHA256(secret, "xync v2 qr-pair" || transcript))"""
    return b64e(hmac.new(secret, QR_PROOF_LABEL + transcript, hashlib.sha256).digest())


def qr_uri(device_id: str, name: str, identity_pub: bytes, secret: bytes, addresses: list[str]) -> str:
    q = urllib.parse.quote
    return (f"xync://pair?v=1&id={q(device_id, safe='')}&n={q(name, safe='')}&k={b64url(identity_pub)}"
            f"&s={b64url(secret)}&a={','.join(addresses)}")


@dataclass
class QrPairing:
    device_id: str
    name: str
    identity_pub: bytes
    secret: bytes
    addresses: list  # of (host, port)


def parse_qr(uri: str) -> QrPairing:
    u = urllib.parse.urlsplit(uri)
    if u.scheme != "xync" or u.netloc != "pair":
        raise ValueError("not a Xync pairing code")
    q = {k: v[0] for k, v in urllib.parse.parse_qs(u.query, keep_blank_values=True).items()}
    if q.get("v") != "1":
        raise ValueError("unsupported QR version")
    k, s = b64url_d(q["k"]), b64url_d(q["s"])
    if len(k) != 32 or len(s) != 16:
        raise ValueError("bad key or secret length")
    addrs = []
    for a in filter(None, q.get("a", "").split(",")):
        host, _, port = a.rpartition(":")
        if not host or not port.isdigit() or not 0 < int(port) < 65536:
            raise ValueError(f"bad address {a!r}")
        addrs.append((host, int(port)))
    if not q.get("id"):
        raise ValueError("missing id")
    return QrPairing(q["id"], q.get("n", ""), k, s, addrs)


# ---------------------------------------------------------------------------
# keys
# ---------------------------------------------------------------------------

@dataclass
class KeyPair:
    priv: bytes
    pub: bytes

    @staticmethod
    def generate() -> "KeyPair":
        return KeyPair.from_private(X25519PrivateKey.generate().private_bytes(
            serialization.Encoding.Raw, serialization.PrivateFormat.Raw, serialization.NoEncryption()))

    @staticmethod
    def from_private(priv: bytes) -> "KeyPair":
        k = X25519PrivateKey.from_private_bytes(priv)
        pub = k.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)
        return KeyPair(priv=priv, pub=pub)


def x25519(priv: bytes, pub: bytes) -> bytes:
    # raises ValueError on an all-zero result (low-order point), as the spec requires
    return X25519PrivateKey.from_private_bytes(priv).exchange(X25519PublicKey.from_public_bytes(pub))


def hkdf32(ikm: bytes, salt: bytes, info: bytes) -> bytes:
    return HKDF(algorithm=hashes.SHA256(), length=32, salt=salt, info=info).derive(ikm)


@dataclass
class SessionKeys:
    transcript: bytes
    ikm: bytes
    mac_to_phone: bytes
    phone_to_mac: bytes
    code: str

    def send_key(self, platform: str) -> bytes:
        return self.mac_to_phone if platform == "macos" else self.phone_to_mac

    def recv_key(self, platform: str) -> bytes:
        return self.phone_to_mac if platform == "macos" else self.mac_to_phone


def derive_session(my_hello: dict, peer_hello: dict, my_identity_priv: bytes, my_ephemeral_priv: bytes) -> SessionKeys:
    dh_eph = x25519(my_ephemeral_priv, b64d(peer_hello["ephemeralPub"]))
    dh_id = x25519(my_identity_priv, b64d(peer_hello["identityPub"]))
    ikm = dh_eph + dh_id
    t = transcript_hash(my_hello, peer_hello)
    return SessionKeys(
        transcript=t,
        ikm=ikm,
        mac_to_phone=hkdf32(ikm, t, INFO_MAC_TO_PHONE),
        phone_to_mac=hkdf32(ikm, t, INFO_PHONE_TO_MAC),
        code=pairing_code(t),
    )


# ---------------------------------------------------------------------------
# AEAD + framing (PROTOCOL.md §3, §4.6)
# ---------------------------------------------------------------------------

def nonce_for(counter: int) -> bytes:
    return b"\x00\x00\x00\x00" + struct.pack(">Q", counter)


class DirectionalCipher:
    def __init__(self, key: bytes):
        self._aead = ChaCha20Poly1305(key)
        self.counter = 0

    def seal(self, plaintext: bytes) -> bytes:
        if self.counter >= 2**64 - 1:
            raise ProtocolError("nonce counter exhausted")
        ct = self._aead.encrypt(nonce_for(self.counter), plaintext, None)
        self.counter += 1
        return ct

    def open(self, ciphertext: bytes) -> bytes:
        pt = self._aead.decrypt(nonce_for(self.counter), ciphertext, None)  # raises InvalidTag
        self.counter += 1
        return pt


def encode_inner(msg: dict, payload: bytes = b"") -> bytes:
    if payload or "payloadSize" in msg:
        if msg.get("payloadSize") != len(payload):
            raise ValueError("payloadSize does not match payload length")
    j = json_bytes(msg)
    return struct.pack(">I", len(j)) + j + payload


def decode_inner(body: bytes) -> tuple[dict, bytes]:
    if len(body) < 4:
        raise ProtocolError("inner frame too short")
    (jlen,) = struct.unpack(">I", body[:4])
    if 4 + jlen > len(body):
        raise ProtocolError("json length exceeds frame")
    try:
        msg = json.loads(body[4:4 + jlen].decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as e:
        raise ProtocolError(f"bad json: {e}") from e
    if not isinstance(msg, dict) or not isinstance(msg.get("type"), str):
        raise ProtocolError("message is not an object with a type")
    payload = body[4 + jlen:]
    expected = msg.get("payloadSize", 0)
    if not isinstance(expected, int) or len(payload) != expected:
        raise ProtocolError(f"payload length {len(payload)} != payloadSize {expected}")
    return msg, payload


def wire_frame(body: bytes) -> bytes:
    if len(body) > MAX_FRAME:
        raise ValueError("frame too large")
    return struct.pack(">I", len(body)) + body


async def read_frame(reader, limit: int = MAX_FRAME) -> bytes:
    hdr = await reader.readexactly(4)
    (n,) = struct.unpack(">I", hdr)
    if n > limit:
        raise ProtocolError(f"frame length {n} exceeds limit {limit}")
    return await reader.readexactly(n)


# ---------------------------------------------------------------------------
# beacon (PROTOCOL.md §2.1)
# ---------------------------------------------------------------------------

def beacon_bytes(device_id: str, port: int, name: str | None = None) -> bytes:
    b = {"xync": BEACON_FORMAT, "id": device_id, "port": port, "v": PROTOCOL_VERSION}
    if name:
        b["name"] = name
    return json_bytes(b)


def parse_beacon(data: bytes) -> dict | None:
    try:
        b = json.loads(data.decode("utf-8"))
    except Exception:
        return None
    if not isinstance(b, dict) or b.get("xync") != BEACON_FORMAT:
        return None
    if not isinstance(b.get("id"), str) or not isinstance(b.get("port"), int) or not isinstance(b.get("v"), int):
        return None
    return b


# ---------------------------------------------------------------------------
# schema validation
# ---------------------------------------------------------------------------

_schema_cache = None


def load_schema() -> dict:
    global _schema_cache
    if _schema_cache is None:
        _schema_cache = json.loads(SCHEMA_PATH.read_text())
    return _schema_cache


def message_spec(type_: str) -> dict | None:
    return load_schema()["messages"].get(type_)


def is_action(type_: str) -> bool:
    spec = message_spec(type_)
    return bool(spec and spec.get("ack"))


def is_queued_action(type_: str) -> bool:
    spec = message_spec(type_)
    return bool(spec and spec.get("ack") and spec.get("queue"))


def dedupes(type_: str) -> bool:
    spec = message_spec(type_)
    return bool(spec) and spec.get("dedupe", True)


def _check_value(t: str, v, path: str, errors: list, strict: bool):
    schema = load_schema()
    if t == "string":
        ok = isinstance(v, str)
    elif t == "int":
        ok = isinstance(v, int) and not isinstance(v, bool)
    elif t == "number":
        ok = isinstance(v, (int, float)) and not isinstance(v, bool)
    elif t == "bool":
        ok = isinstance(v, bool)
    elif t == "uuid":
        ok = isinstance(v, str) and bool(UUID_RE.match(v))
    elif t == "hex256":
        ok = isinstance(v, str) and bool(HEX256_RE.match(v))
    elif t == "b64":
        try:
            b64d(v)
            ok = True
        except Exception:
            ok = False
    elif t.startswith("enum:"):
        ok = v in t[5:].split("|")
    elif t.startswith("array<") and t.endswith(">"):
        if not isinstance(v, list):
            errors.append(f"{path}: expected array")
            return
        for i, item in enumerate(v):
            _check_value(t[6:-1], item, f"{path}[{i}]", errors, strict)
        return
    elif t in schema["objects"]:
        if not isinstance(v, dict):
            errors.append(f"{path}: expected object {t}")
            return
        _check_fields(schema["objects"][t], v, path, errors, strict)
        return
    else:
        errors.append(f"{path}: unknown schema type {t}")
        return
    if not ok:
        errors.append(f"{path}: expected {t}, got {v!r:.60}")


def _check_fields(fields: dict, obj: dict, path: str, errors: list, strict: bool, skip=()):
    known = set(skip)
    for name, t in fields.items():
        optional = name.endswith("?")
        key = name.rstrip("?")
        known.add(key)
        if key not in obj:
            if not optional:
                errors.append(f"{path}.{key}: missing")
            continue
        if obj[key] is None:
            errors.append(f"{path}.{key}: null is not allowed (omit the field)")
            continue
        _check_value(t, obj[key], f"{path}.{key}", errors, strict)
    if strict:
        for key in obj:
            if key not in known:
                errors.append(f"{path}.{key}: not in schema")


def validate_message(msg: dict, strict: bool = True) -> list[str]:
    """Return a list of problems (empty = valid). strict=True also flags unknown fields."""
    errors: list[str] = []
    t = msg.get("type")
    spec = message_spec(t) if isinstance(t, str) else None
    if spec is None:
        return [f"unknown type {t!r}"]
    if not (isinstance(msg.get("id"), str) and UUID_RE.match(msg["id"])):
        errors.append(f"{t}.id: expected lowercase uuid")
    if not (isinstance(msg.get("ts"), int) and not isinstance(msg.get("ts"), bool)):
        errors.append(f"{t}.ts: expected int ms")
    _check_fields(spec["fields"], msg, t, errors, strict, skip=("type", "id", "ts"))
    if t == "clipboard" and isinstance(msg.get("text"), str) and msg.get("hash") != text_hash(msg["text"]):
        errors.append("clipboard.hash: does not match SHA-256 of text")
    return errors


def load_fixtures() -> dict[str, dict]:
    """{fixture file stem: message}"""
    return {p.stem: json.loads(p.read_text()) for p in sorted(FIXTURES_DIR.glob("*.json"))}
