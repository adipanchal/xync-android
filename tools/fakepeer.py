#!/usr/bin/env python3
"""fakepeer: a complete protocol peer for testing one app without the other.

    # act as the Mac (server): the real Android app connects to this
    tools/.venv/bin/python tools/fakepeer.py --as mac --pair

    # act as the phone (client): connects to the real Mac app (discovers it automatically)
    tools/.venv/bin/python tools/fakepeer.py --as phone --pair
    tools/.venv/bin/python tools/fakepeer.py --as phone --connect 192.168.1.20:52100

Implements PROTOCOL.md: discovery (UDP beacon + Bonjour), hello.commit/hello handshake,
X25519/HKDF/ChaCha20-Poly1305, framing, pairing code, ping/pong + silence timeout,
sync.snapshot, ack/retry queue with TTL, dedupe with ack replay, reconnect with backoff.

Type `help` at the prompt for commands (send any fixture, confirm pairing, drop the
connection to test reconnect, ...). Identity and pairing are kept in ~/.xync-fakepeer/<role>/.
"""
from __future__ import annotations

import argparse
import asyncio
import hmac
import json
import os
import random
import shlex
import shutil
import socket
import sys
import time
from collections import OrderedDict
from dataclasses import dataclass, field
from pathlib import Path

from cryptography.exceptions import InvalidTag

import xyncproto as bp
from filetransfer import Files

try:  # optional: Bonjour
    from zeroconf import ServiceStateChange
    from zeroconf.asyncio import AsyncServiceBrowser, AsyncServiceInfo, AsyncZeroconf
    HAVE_ZEROCONF = True
except Exception:  # pragma: no cover
    HAVE_ZEROCONF = False

try:
    import ifaddr
except Exception:  # pragma: no cover
    ifaddr = None


# ---------------------------------------------------------------------------
# output
# ---------------------------------------------------------------------------

COLOR = sys.stdout.isatty()


def _c(code: str, s: str) -> str:
    return f"\033[{code}m{s}\033[0m" if COLOR else s


def stamp() -> str:
    t = time.time()
    return time.strftime("%H:%M:%S", time.localtime(t)) + f".{int(t * 1000) % 1000:03d}"


def short(obj, full: bool):
    if full:
        return obj
    if isinstance(obj, str) and len(obj) > 120:
        return obj[:60] + f"…({len(obj)} chars)"
    if isinstance(obj, dict):
        return {k: short(v, full) for k, v in obj.items()}
    if isinstance(obj, list):
        return [short(v, full) for v in obj]
    return obj


# ---------------------------------------------------------------------------
# persistent state
# ---------------------------------------------------------------------------

class Store:
    """Identity + paired peers, in a JSON file (Keychain / EncryptedSharedPreferences in the apps)."""

    def __init__(self, directory: Path | None, role: str, name: str | None):
        self.path = directory / "state.json" if directory else None
        data = {}
        if self.path and self.path.exists():
            data = json.loads(self.path.read_text())
        if "deviceId" not in data:
            data = {"deviceId": bp.new_id(), "identityPriv": bp.b64e(bp.KeyPair.generate().priv), "peers": []}
        data["name"] = name or data.get("name") or ("FakePeer Mac" if role == "mac" else "FakePeer Phone")
        self.data = data
        self.identity = bp.KeyPair.from_private(bp.b64d(data["identityPriv"]))
        self.save()

    @property
    def device_id(self) -> str:
        return self.data["deviceId"]

    @property
    def name(self) -> str:
        return self.data["name"]

    @property
    def peers(self) -> list[dict]:
        return self.data["peers"]

    def find_peer(self, device_id: str, identity_pub: str) -> dict | None:
        for p in self.peers:
            if p["deviceId"] == device_id and p["identityPub"] == identity_pub:
                return p
        return None

    def save_peer(self, hello: dict, single: bool):
        rec = {k: hello[k] for k in ("deviceId", "identityPub", "name", "platform")}
        others = [] if single else [p for p in self.peers if p["deviceId"] != rec["deviceId"]]
        self.data["peers"] = others + [rec]
        self.save()

    def forget(self):
        self.data["peers"] = []
        self.data.pop("lastAddr", None)
        self.save()

    def save(self):
        if self.path:
            self.path.parent.mkdir(parents=True, exist_ok=True)
            self.path.write_text(json.dumps(self.data, indent=2))
            os.chmod(self.path, 0o600)


# ---------------------------------------------------------------------------
# session
# ---------------------------------------------------------------------------

class Closed(Exception):
    def __init__(self, reason: str):
        super().__init__(reason)
        self.reason = reason


@dataclass
class Pending:
    msg: dict
    payload: bytes
    retry: bool
    ttl_ms: int | None
    sent: bool = False

    def expired(self) -> bool:
        return self.ttl_ms is not None and bp.now_ms() - self.msg["ts"] > self.ttl_ms


class Session:
    def __init__(self, peer: "Peer", reader: asyncio.StreamReader, writer: asyncio.StreamWriter, addr: str):
        self.peer = peer
        self.reader = reader
        self.writer = writer
        self.addr = addr
        self.state = "handshake"        # handshake | pairing | paired | closed
        self.peer_hello: dict | None = None
        self.keys: bp.SessionKeys | None = None
        self.tx: bp.DirectionalCipher | None = None
        self.rx: bp.DirectionalCipher | None = None
        self.authenticated = False
        self.local_confirmed = False
        self.remote_confirmed = False
        self.pairing_started = 0.0
        self.last_rx = time.monotonic()
        self.last_tx = time.monotonic()
        self.close_reason: str | None = None
        self.was_paired = False         # reached a paired session (resets the reconnect backoff)

    @property
    def peer_id(self) -> str | None:
        return self.peer_hello["deviceId"] if self.peer_hello else None

    @property
    def peer_name(self) -> str:
        return self.peer_hello["name"] if self.peer_hello else self.addr

    # -- plaintext handshake frames --------------------------------------
    async def send_plain(self, msg: dict):
        self.peer.log_msg("->", msg, plain=True)
        self.writer.write(bp.wire_frame(bp.encode_inner(msg)))
        await self.writer.drain()

    async def recv_plain(self, expect: str) -> dict:
        body = await bp.read_frame(self.reader, limit=bp.MAX_HANDSHAKE_FRAME)
        msg, _ = bp.decode_inner(body)
        self.peer.log_msg("<-", msg, plain=True)
        if msg["type"] == "error":
            raise Closed(f"peer error: {msg.get('code')}")
        if msg["type"] != expect:
            raise bp.ProtocolError(f"expected {expect}, got {msg['type']}")
        return msg

    # -- encrypted frames -------------------------------------------------
    async def send(self, msg: dict, payload: bytes = b""):
        if self.state == "closed" or self.tx is None:
            raise Closed("not connected")
        body = self.tx.seal(bp.encode_inner(msg, payload))   # seal+write are synchronous: order kept
        self.writer.write(bp.wire_frame(body))
        self.last_tx = time.monotonic()
        if msg["type"] not in ("ping", "pong", "mirror.frame") or self.peer.args.show_ping:
            self.peer.log_msg("->", msg, payload=payload)
        await self.writer.drain()

    async def handshake(self):
        p = self.peer
        eph = bp.KeyPair.generate()
        my_hello = bp.make_msg(
            "hello", deviceId=p.store.device_id, name=p.store.name, platform=p.platform,
            protocolVersion=p.args.protocol_version, identityPub=bp.b64e(p.store.identity.pub),
            ephemeralPub=bp.b64e(eph.pub))
        if p.role == "phone":
            await self.send_plain(bp.make_msg("hello.commit", commit=bp.b64e(bp.hello_commit(my_hello))))
            peer_hello = await self.recv_plain("hello")
            await self.send_plain(my_hello)
            await self._check_version(peer_hello)
        else:
            commit_msg = await self.recv_plain("hello.commit")
            await self.send_plain(my_hello)
            peer_hello = await self.recv_plain("hello")
            await self._check_version(peer_hello)
            if bp.b64d(commit_msg["commit"]) != bp.hello_commit(peer_hello):
                await self._plain_error("handshake_failed", "hello does not match hello.commit")
                raise Closed("handshake_failed: commit mismatch")
        errs = bp.validate_message(peer_hello, strict=False)
        expected_platform = "android" if p.role == "mac" else "macos"
        if errs or peer_hello["platform"] != expected_platform:
            await self._plain_error("handshake_failed", "invalid hello")
            raise Closed(f"handshake_failed: {errs or 'wrong platform'}")
        self.peer_hello = peer_hello
        self.keys = bp.derive_session(my_hello, peer_hello, p.store.identity.priv, eph.priv)
        self.tx = bp.DirectionalCipher(self.keys.send_key(p.platform))
        self.rx = bp.DirectionalCipher(self.keys.recv_key(p.platform))

    async def _check_version(self, peer_hello: dict):
        if peer_hello.get("protocolVersion") != self.peer.args.protocol_version:
            self.peer.version_mismatch = True
            self.peer.emit("version_mismatch", peer_hello.get("protocolVersion"))
            await self._plain_error("version_mismatch")
            self.peer.banner(f"Update the other app (peer protocolVersion "
                             f"{peer_hello.get('protocolVersion')}, mine {self.peer.args.protocol_version})")
            raise Closed("version_mismatch")

    async def _plain_error(self, code: str, message: str | None = None):
        try:
            await self.send_plain(bp.make_msg("error", code=code, message=message))
        except Exception:
            pass

    async def run(self):
        try:
            await asyncio.wait_for(self.handshake(), bp.HANDSHAKE_TIMEOUT)
            await self.peer.on_handshake(self)
            if self.state == "closed":
                return
            tasks = [asyncio.create_task(self._read_loop()), asyncio.create_task(self._liveness_loop())]
            try:
                done, _ = await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
            finally:
                for t in tasks:
                    t.cancel()
            for t in done:
                if not t.cancelled() and t.exception():
                    raise t.exception()
        except Closed as e:
            self.close_reason = self.close_reason or e.reason
        except asyncio.TimeoutError:
            self.close_reason = self.close_reason or "handshake timeout"
        except asyncio.IncompleteReadError:
            self.close_reason = self.close_reason or "connection closed by peer"
        except bp.ProtocolError as e:
            self.close_reason = self.close_reason or f"protocol error: {e}"
        except (ConnectionError, OSError) as e:
            self.close_reason = self.close_reason or f"socket error: {e}"
        finally:
            await self.close(self.close_reason or "closed")

    async def _read_loop(self):
        while self.state != "closed":
            body = await bp.read_frame(self.reader)
            try:
                inner = self.rx.open(body)
            except InvalidTag:
                if not self.authenticated:
                    try:
                        msg, _ = bp.decode_inner(body)
                        if msg.get("type") == "error":
                            self.peer.log_msg("<-", msg, plain=True)
                            raise Closed(f"peer error: {msg.get('code')}")
                    except bp.ProtocolError:
                        pass
                raise Closed("decryption failed")
            self.last_rx = time.monotonic()
            msg, payload = bp.decode_inner(inner)
            if not self.authenticated:
                self.authenticated = True
                await self.peer.on_authenticated(self)
            await self.peer.on_message(self, msg, payload)

    async def _liveness_loop(self):
        while self.state != "closed":
            await asyncio.sleep(0.5)
            now = time.monotonic()
            if now - self.last_rx > self.peer.args.silence_timeout:
                raise Closed("silence timeout")
            if self.state == "pairing" and now - self.pairing_started > bp.PAIRING_TIMEOUT:
                await self.send(bp.make_msg("error", code="pairing_timeout"))
                raise Closed("pairing_timeout")
            if now - self.last_tx > self.peer.args.ping_idle:
                await self.send(bp.make_msg("ping"))

    async def close(self, reason: str):
        if self.state == "closed":
            return
        self.state = "closed"
        self.close_reason = reason
        try:
            self.writer.close()
        except Exception:
            pass
        await self.peer.on_closed(self, reason)


# ---------------------------------------------------------------------------
# peer
# ---------------------------------------------------------------------------

class Peer:
    def __init__(self, args):
        self.args = args
        self.role = args.role
        self.platform = "macos" if self.role == "mac" else "android"
        state_dir = None if args.ephemeral else Path(args.state or Path.home() / ".xync-fakepeer" / self.role)
        self.store = Store(state_dir, self.role, args.name)
        self.pairing_mode = bool(args.pair) or (self.role == "phone" and not self.store.peers)
        self.paused = False   # mac: the user disconnected the phone (§4.11)
        self.resume = False   # phone: the user asked to connect (§4.11)
        self.sessions: dict[str, Session] = {}      # authenticated, by peer deviceId
        self.active: Session | None = None
        self.queue: "OrderedDict[str, Pending]" = OrderedDict()
        self.seen: "OrderedDict[str, dict | None]" = OrderedDict()   # dedupe: id -> ack we sent
        self.peer_view: dict = {}
        self.notifications: dict[str, dict] = {}
        self.last_clipboard: dict | None = None     # {hash, ts, text}
        self.events: asyncio.Queue = asyncio.Queue()
        self.version_mismatch = False
        self.port: int | None = None
        self.discovered: dict[str, dict] = {}       # mac deviceId -> {host, port, v, name, seen}
        self.kick = asyncio.Event()
        self.running = True
        self._tasks: list[asyncio.Task] = []
        self._server = None
        self._azc = None
        self.qr_secret: bytes | None = None          # mac: the QR's secret while pairing mode is on (§4.12)
        self.qr: "bp.QrPairing | None" = bp.parse_qr(args.qr) if getattr(args, "qr", None) else None  # phone
        if self.qr:
            self.pairing_mode = True
        self.processed: list[dict] = []              # every handled message (tests inspect this)
        self._mirror_task = None
        files_dir = Path(args.files_dir) if args.files_dir else (
            (state_dir / "files") if state_dir else Path.home() / ".xync-fakepeer" / f"{self.role}-ephemeral" / "files")
        self.files = Files(self, files_dir, drop_after_chunks=args.drop_after_chunks)

    # -- logging ------------------------------------------------------------
    def log(self, text: str):
        if self.args.quiet:
            return
        print(f"{_c('2', stamp())} {text}", flush=True)

    def banner(self, text: str):
        self.log(_c("1;33", f"*** {text} ***"))

    def log_msg(self, arrow: str, msg: dict, payload: bytes = b"", plain: bool = False):
        if self.args.quiet:
            return
        body = {k: v for k, v in msg.items() if k not in ("type", "id", "ts")}
        tag = " (plaintext)" if plain else ""
        extra = f" +{len(payload)} bytes" if payload else ""
        color = "36" if arrow == "->" else "32"
        self.log(f"{_c(color, arrow)} {_c('1', msg['type'])}{tag} "
                 f"{json.dumps(short(body, self.args.full), ensure_ascii=False)}{extra}  {_c('2', msg['id'][:8])}")

    def emit(self, kind: str, data=None):
        self.events.put_nowait((kind, data))

    # -- lifecycle ------------------------------------------------------------
    async def start(self):
        self.log(f"{self.role} '{self.store.name}' deviceId={self.store.device_id}")
        for p in self.store.peers:
            self.log(f"paired with {p['platform']} '{p['name']}' {p['deviceId']}")
        if self.pairing_mode:
            self.banner("pairing mode ON")
        self._tasks.append(asyncio.create_task(self._ttl_loop()))
        if self.role == "mac":
            await self._start_server()
            if self.pairing_mode:
                self._new_qr()
        else:
            if not self.args.no_beacon:
                self._tasks.append(asyncio.create_task(self._beacon_listener()))
            if HAVE_ZEROCONF and not self.args.no_bonjour:
                self._tasks.append(asyncio.create_task(self._bonjour_browse()))
            self._tasks.append(asyncio.create_task(self._connect_loop()))

    async def stop(self):
        self.running = False
        for s in list(self.sessions.values()) + ([self.active] if self.active else []):
            await s.close("shutdown")
        for t in self._tasks:
            t.cancel()
        if self._server:
            self._server.close()
        if self._azc:
            await self._azc.async_close()

    # -- Mac: server, beacon, Bonjour -----------------------------------------
    async def _start_server(self):
        try:
            self._server = await asyncio.start_server(self._accept, "0.0.0.0", self.args.port)
        except OSError:
            self.log(f"port {self.args.port} busy, using a free port")
            self._server = await asyncio.start_server(self._accept, "0.0.0.0", 0)
        self.port = self._server.sockets[0].getsockname()[1]
        self.log(f"listening on TCP {self.port}")
        if not self.args.no_beacon:
            self._tasks.append(asyncio.create_task(self._beacon_sender()))
        if HAVE_ZEROCONF and not self.args.no_bonjour:
            try:
                await self._bonjour_register()
            except Exception as e:
                self.log(f"Bonjour registration failed: {e}")

    async def _accept(self, reader, writer):
        peername = writer.get_extra_info("peername")
        addr = f"{peername[0]}:{peername[1]}" if peername else "?"
        sock = writer.get_extra_info("socket")
        if sock is not None:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
        self.log(f"connection from {addr}")
        await Session(self, reader, writer, addr).run()

    def _local_ipv4(self) -> list[str]:
        out = []
        if ifaddr:
            for adapter in ifaddr.get_adapters():
                for ip in adapter.ips:
                    if isinstance(ip.ip, str) and not ip.ip.startswith(("127.", "169.254.")):
                        out.append(ip.ip)
        return out or ["127.0.0.1"]

    def _new_qr(self):
        """Mac: a fresh secret each time pairing mode starts (§4.12)."""
        self.qr_secret = os.urandom(16)
        addrs = [f"{h}:{self.port}" for h in (self.args.qr_host or self._local_ipv4())]
        uri = bp.qr_uri(self.store.device_id, self.store.name, self.store.identity.pub, self.qr_secret, addrs)
        self.banner(f"QR: {uri}")
        self.emit("qr", uri)

    def _broadcast_targets(self) -> list[str]:
        targets = {"255.255.255.255"}
        if ifaddr:
            for adapter in ifaddr.get_adapters():
                for ip in adapter.ips:
                    if isinstance(ip.ip, str) and not ip.ip.startswith("127.") and ip.network_prefix < 32:
                        a = int.from_bytes(socket.inet_aton(ip.ip), "big")
                        mask = (0xFFFFFFFF << (32 - ip.network_prefix)) & 0xFFFFFFFF
                        targets.add(socket.inet_ntoa(((a & mask) | (~mask & 0xFFFFFFFF)).to_bytes(4, "big")))
        return sorted(targets)

    async def _beacon_sender(self):
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        sock.setblocking(False)
        data = bp.beacon_bytes(self.store.device_id, self.port, self.store.name)
        self.log(f"UDP beacon every 2s -> :{bp.BEACON_PORT} {data.decode()}")
        while self.running:
            for t in self._broadcast_targets():
                try:
                    sock.sendto(data, (t, self.args.beacon_port))
                except OSError:
                    pass
            await asyncio.sleep(2)

    async def _bonjour_register(self):
        addrs = []
        if ifaddr:
            for adapter in ifaddr.get_adapters():
                for ip in adapter.ips:
                    if isinstance(ip.ip, str) and not ip.ip.startswith("127."):
                        addrs.append(socket.inet_aton(ip.ip))
        self._azc = AsyncZeroconf()
        info = AsyncServiceInfo(
            f"{bp.SERVICE_TYPE}.local.", f"{self.store.name}.{bp.SERVICE_TYPE}.local.",
            addresses=addrs, port=self.port,
            properties={"id": self.store.device_id, "v": str(bp.PROTOCOL_VERSION)},
            server=f"{socket.gethostname().split('.')[0]}-fakepeer.local.")
        await self._azc.async_register_service(info, allow_name_change=True)
        self.log(f"Bonjour: registered {bp.SERVICE_TYPE} '{self.store.name}' port {self.port}")

    # -- Phone: discovery + connect loop --------------------------------------
    def _accept_discovery(self, mac_id: str) -> bool:
        if self.pairing_mode:
            return True
        return any(p["deviceId"] == mac_id for p in self.store.peers)

    def _discovered(self, source: str, mac_id: str, host: str, port: int, v: int, name: str | None):
        if not self._accept_discovery(mac_id):
            return
        new = mac_id not in self.discovered or self.discovered[mac_id]["host"] != host \
            or self.discovered[mac_id]["port"] != port
        self.discovered[mac_id] = {"host": host, "port": port, "v": v, "name": name, "seen": time.monotonic()}
        if new:
            self.log(f"discovered Mac '{name}' {mac_id[:8]} at {host}:{port} v{v} via {source}")
        if self.active is None:
            if self.version_mismatch and v == self.args.protocol_version:
                self.version_mismatch = False
                self.log("peer now advertises a matching protocol version: reconnecting")
            self.kick.set()

    async def _beacon_listener(self):
        loop = asyncio.get_running_loop()
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        if hasattr(socket, "SO_REUSEPORT"):
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEPORT, 1)
        sock.bind(("", self.args.beacon_port))
        sock.setblocking(False)
        self.log(f"listening for UDP beacons on :{self.args.beacon_port}")
        while self.running:
            data, (host, _) = await loop.sock_recvfrom(sock, 2048)
            b = bp.parse_beacon(data)
            if b:
                self._discovered("beacon", b["id"], host, b["port"], b["v"], b.get("name"))

    async def _bonjour_browse(self):
        self._azc = AsyncZeroconf()
        stype = f"{bp.SERVICE_TYPE}.local."

        async def resolve(name):
            info = AsyncServiceInfo(stype, name)
            if await info.async_request(self._azc.zeroconf, 3000):
                props = {k.decode(): (v.decode() if v else "") for k, v in info.properties.items()}
                addrs = info.parsed_addresses()
                v4 = [a for a in addrs if ":" not in a]
                if props.get("id") and (v4 or addrs):
                    self._discovered("bonjour", props["id"], (v4 or addrs)[0], info.port,
                                     int(props.get("v", "0") or 0), name.split(".")[0])

        def handler(zeroconf, service_type, name, state_change):
            if state_change in (ServiceStateChange.Added, ServiceStateChange.Updated):
                asyncio.ensure_future(resolve(name))

        self._browser = AsyncServiceBrowser(self._azc.zeroconf, stype, handlers=[handler])
        self.log(f"Bonjour: browsing {bp.SERVICE_TYPE}")

    def _candidates(self) -> list[tuple[str, int, str]]:
        out = []
        if self.args.connect:
            host, _, port = self.args.connect.rpartition(":")
            out.append((host, int(port), "manual"))
            return out
        if self.qr and self.pairing_mode:
            out = [(h, p, f"QR '{self.qr.name}'") for h, p in self.qr.addresses]
            d = self.discovered.get(self.qr.device_id)
            if d and (d["host"], d["port"]) not in self.qr.addresses:
                out.append((d["host"], d["port"], "discovered (QR Mac)"))
            return out
        last = self.store.data.get("lastAddr")
        if last and not self.pairing_mode:
            out.append((last["host"], last["port"], "cached"))
        for mac_id, d in sorted(self.discovered.items(), key=lambda kv: -kv[1]["seen"]):
            if self._accept_discovery(mac_id) and (d["host"], d["port"]) not in [(h, p) for h, p, _ in out]:
                out.append((d["host"], d["port"], f"discovered '{d['name']}'"))
        return out

    async def _connect_loop(self):
        backoff = 1
        while self.running:
            if self.version_mismatch:
                await self.kick.wait()
                self.kick.clear()
                continue
            authenticated = False
            for host, port, why in self._candidates():
                self.log(f"connecting to {host}:{port} ({why})")
                try:
                    reader, writer = await asyncio.wait_for(asyncio.open_connection(host, port), 5)
                except (OSError, asyncio.TimeoutError) as e:
                    self.log(f"connect failed: {e or type(e).__name__}")
                    continue
                sock = writer.get_extra_info("socket")
                if sock is not None:
                    sock.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
                session = Session(self, reader, writer, f"{host}:{port}")
                await session.run()
                if session.was_paired:
                    authenticated = True
                    if session.peer_id and any(p["deviceId"] == session.peer_id for p in self.store.peers):
                        self.store.data["lastAddr"] = {"host": host, "port": port}
                        self.store.save()
                break
            if not self.running:
                return
            if authenticated:
                backoff = 1
            self.kick.clear()
            if self.version_mismatch:
                self.log("not reconnecting until the Mac advertises a matching version (or 'pair'/restart)")
                continue
            self.log(f"reconnecting in {backoff}s (or as soon as the Mac is seen)")
            try:
                await asyncio.wait_for(self.kick.wait(), backoff)
                backoff = 1
            except asyncio.TimeoutError:
                backoff = min(backoff * 2, 30)
            self.kick.clear()

    # -- session events --------------------------------------------------------
    async def on_handshake(self, s: Session):
        if self.role == "phone" and self.qr and self.pairing_mode:
            if s.peer_hello["deviceId"] != self.qr.device_id or bp.b64d(s.peer_hello["identityPub"]) != self.qr.identity_pub:
                self.banner("That's not the Mac with the QR code")
                await s.close("qr_mismatch")
                return
            await self._start_pairing(s)
            return
        known = self.store.find_peer(s.peer_hello["deviceId"], s.peer_hello["identityPub"])
        if known and self.role == "mac" and self.paused:
            s.state = "held"
            self.log("paused: waiting for the phone's first frame")
        elif known:
            s.state = "paired"
            s.was_paired = True
            self.log(f"handshake ok with paired {s.peer_hello['platform']} '{s.peer_name}'")
            await self._start_paired(s)
        elif self.pairing_mode:
            await self._start_pairing(s)
        else:
            self.banner(f"rejecting unknown device '{s.peer_name}' {s.peer_id} (not in pairing mode)")
            await s.send(bp.make_msg("error", code="not_paired", message="Not paired. Start pairing on both devices."))
            await s.close("not_paired")

    async def _start_pairing(self, s: Session):
        s.state = "pairing"
        s.pairing_started = time.monotonic()
        s.local_confirmed = s.remote_confirmed = False
        self.active = s
        if self.role == "phone" and self.qr:
            await s.send(bp.make_msg("pair.request", proof=bp.qr_proof(self.qr.secret, s.keys.transcript)))
            self.banner(f"PAIRING with '{s.peer_name}' by QR code")
            await self.confirm_pairing()
            return
        await s.send(bp.make_msg("pair.request"))
        self.banner(f"PAIRING with '{s.peer_name}'  code: {s.keys.code}  -> type 'confirm' or 'reject'")
        self.emit("code", s.keys.code)
        if self.args.auto_confirm:
            await self.confirm_pairing()

    async def _on_pair_request(self, s: Session, msg: dict) -> bool:
        """Mac, pairing session: a QR proof confirms on its own (§4.12). False if the session was closed."""
        if self.role != "mac" or "proof" not in msg:
            return True
        ok = self.qr_secret is not None and hmac.compare_digest(msg["proof"], bp.qr_proof(self.qr_secret, s.keys.transcript))
        if not ok:
            self.banner("QR proof doesn't match: qr_invalid")
            await s.send(bp.make_msg("pair.reject", reason="qr_invalid"))
            raise Closed("qr_invalid")
        self.log("QR proof ok: confirming without a code")
        if not s.local_confirmed:
            await self.confirm_pairing()
        return True

    async def _start_paired(self, s: Session):
        self.active = s
        if self.role == "phone" and self.resume:
            self.resume = False
            await s.send(bp.make_msg("session.resume"))
        snap = self._snapshot()
        await s.send(snap)
        for pid, pend in list(self.queue.items()):
            if pend.expired():
                self._fail(pid, "expired")
            else:
                pend.sent = True
                await s.send(pend.msg, pend.payload)

    async def on_authenticated(self, s: Session):
        if s.state == "paired":
            self._register(s)

    def _register(self, s: Session):
        old = self.sessions.get(s.peer_id)
        self.sessions[s.peer_id] = s
        self.active = s
        if old and old is not s and old.state != "closed":
            self.log("new connection replaces the old one")
            asyncio.ensure_future(self._replace(old))
        self.banner(f"CONNECTED to '{s.peer_name}' ({s.addr})")
        self.emit("connected", s)

    async def _replace(self, old: Session):
        try:
            await old.send(bp.make_msg("error", code="replaced"))
        except Exception:
            pass
        await old.close("replaced by a newer connection")

    async def confirm_pairing(self):
        s = self.active
        if not s or s.state != "pairing":
            self.log("no pairing in progress")
            return
        s.local_confirmed = True
        await s.send(bp.make_msg("pair.confirm"))
        await self._maybe_paired(s)

    async def reject_pairing(self):
        s = self.active
        if not s or s.state != "pairing":
            self.log("no pairing in progress")
            return
        await s.send(bp.make_msg("pair.reject", reason="user_rejected"))
        await s.close("pairing rejected locally")

    async def _maybe_paired(self, s: Session):
        if s.local_confirmed and s.remote_confirmed and s.state == "pairing":
            self.store.save_peer(s.peer_hello, single=(self.role == "phone"))
            if self.role == "phone":
                self.store.data["lastAddr"] = {"host": s.addr.rpartition(":")[0], "port": int(s.addr.rpartition(":")[2])}
                self.store.save()
            self.pairing_mode = self.paused = False
            self.qr_secret = None
            if self.role == "phone":
                self.qr = None
            s.state = "paired"
            s.was_paired = True
            self.banner(f"PAIRED with '{s.peer_name}' {s.peer_id}")
            self.emit("paired", s)
            self._register(s)
            await self._start_paired(s)

    async def on_closed(self, s: Session, reason: str):
        self.log(_c("31", f"disconnected from {s.peer_name}: {reason}"))
        if s.peer_id and self.sessions.get(s.peer_id) is s:
            del self.sessions[s.peer_id]
        if self.active is s:
            self.active = None
            for pid, pend in list(self.queue.items()):
                if not pend.retry:
                    self._fail(pid, "disconnected")
        self.emit("closed", reason)

    # -- messages --------------------------------------------------------------
    async def on_message(self, s: Session, msg: dict, payload: bytes):
        t = msg["type"]
        if t not in ("ping", "pong") or self.args.show_ping:
            self.log_msg("<-", msg, payload=payload)
        if self.args.validate:
            for err in bp.validate_message(msg, strict=False):
                self.log(_c("31", f"  schema: {err}"))

        if t == "error":
            if msg.get("code") == "not_paired" and self.qr:
                self.banner("This QR code has expired")
            raise Closed(f"peer error: {msg.get('code')}")
        if s.state == "held" and t == "pair.request":
            await self._start_pairing(s)
            await self._on_pair_request(s, msg)
            return
        if s.state == "held":
            if t != "session.resume":
                await s.send(bp.make_msg("error", code="paused", message="Disconnected on the Mac"))
                raise Closed("paused")
            self.banner("the phone's user reconnected")
            self.paused = False
            s.state = "paired"
            s.was_paired = True
            self._register(s)
            await self._start_paired(s)
            return
        if s.state == "pairing":
            if t == "pair.confirm":
                s.remote_confirmed = True
                self.log("peer confirmed the code" + ("" if s.local_confirmed else " (waiting for your 'confirm')"))
                await self._maybe_paired(s)
            elif t == "pair.reject":
                reason = msg.get("reason")
                self.banner("This QR code has expired" if reason == "qr_invalid" else "peer rejected pairing")
                raise Closed("qr_invalid" if reason == "qr_invalid" else "pairing_rejected")
            elif t == "pair.request":
                await self._on_pair_request(s, msg)
            elif t == "ping":
                await s.send(bp.make_msg("pong", refId=msg["id"]))
            elif t != "pong":
                self.log(f"  (ignored during pairing: {t})")
            return

        if t == "pair.request":
            self.banner("peer lost its pairing and asks to pair again")
            await self._start_pairing(s)
            await self._on_pair_request(s, msg)
            return

        spec = bp.message_spec(t)
        if spec is None:
            self.log(f"  (unknown type {t}: ignored)")
            return
        if bp.dedupes(t):
            if msg["id"] in self.seen:
                ack = self.seen[msg["id"]]
                self.log(f"  duplicate {msg['id'][:8]}: not processed again" + ("; re-sending ack" if ack else ""))
                if ack:
                    await s.send(dict(ack, id=bp.new_id(), ts=bp.now_ms()))
                return
            self.seen[msg["id"]] = None
            while len(self.seen) > bp.DEDUPE_SIZE:
                self.seen.popitem(last=False)

        self.processed.append(msg)
        self.emit("rx", msg)
        if t.startswith("file."):
            ok, error = await self.files.on_message(msg, payload)
            ack = bp.make_msg("ack", refId=msg["id"], ok=ok, error=error)
            if bp.dedupes(t):
                self.seen[msg["id"]] = ack
            await s.send(ack)
            return
        if t == "mirror.start" and self.args.mirror_busy_once:
            self.args.mirror_busy_once = False
            self.seen[msg["id"]] = ack = bp.make_msg("ack", refId=msg["id"], ok=False, error="busy")
            await s.send(ack)
            return
        await self._handle(s, msg, payload)

        if spec.get("ack"):
            if self.args.ack == "none":
                self.log("  (--ack none: not acknowledging)")
                return
            ok = self.args.ack == "ok"
            ack = bp.make_msg("ack", refId=msg["id"], ok=ok, error=None if ok else "failed")
            if bp.dedupes(t):
                self.seen[msg["id"]] = ack
            await s.send(ack)

    async def _handle(self, s: Session, msg: dict, payload: bytes):
        t = msg["type"]
        if t == "ping":
            await s.send(bp.make_msg("pong", refId=msg["id"]))
        elif t == "ack":
            pend = self.queue.pop(msg["refId"], None)
            if pend:
                result = "ok" if msg["ok"] else f"FAILED ({msg.get('error', 'failed')})"
                if pend.msg["type"] != "file.chunk" or not msg["ok"]:
                    self.log(f"  {pend.msg['type']} {msg['refId'][:8]} acked: {result}")
                self.emit("ack", msg)
                if pend.msg["type"].startswith("file."):
                    self.files.on_ack(pend.msg, msg["ok"], msg.get("error"))
        elif t == "sync.snapshot":
            self.peer_view = msg
            self.notifications = {n["key"]: n for n in msg.get("notifications", [])}
            await self._clipboard_catchup(s, msg.get("clipboard"))
            await self.files.on_session_start()
            if self.role == "mac" and self.args.wallpaper:
                await self._mac_wallpaper(s)
        elif t == "notif.posted":
            self.notifications[msg["key"]] = msg
        elif t == "notif.removed":
            self.notifications.pop(msg["key"], None)
        elif t == "clipboard":
            if self.last_clipboard and self.last_clipboard["hash"] == msg["hash"]:
                self.log("  (same hash as last clipboard: ignored)")
            else:
                self.last_clipboard = {"hash": msg["hash"], "ts": msg["ts"], "text": msg["text"]}
        elif t == "battery":
            self.peer_view["battery"] = {"level": msg["level"], "charging": msg["charging"]}
        elif t == "dnd.state":
            self.peer_view["dnd"] = {"on": msg["on"]}
        elif t == "call.state":
            self.peer_view["call"] = {k: msg[k] for k in ("state", "number", "contactName", "muted") if k in msg}
        elif self.role == "phone" and not self.args.no_auto_respond:
            if t == "sms.threads.get":
                await s.send(self._fixture("sms.threads", refId=msg["id"]))
            elif t == "sms.messages.get":
                await s.send(self._fixture("sms.messages", refId=msg["id"], threadId=msg["threadId"]))
            elif t == "calls.log.get":
                await s.send(self._fixture("calls.log", refId=msg["id"], hasMore=False))
            elif t == "contacts.get":
                await s.send(self._fixture("contacts", refId=msg["id"]))
            elif t == "notif.apps.get":
                await s.send(self._fixture("notif.apps", refId=msg["id"]))
            elif t == "contacts.photos.get":
                f = self._fixture("contacts.photos")
                photos = [p for p in f["photos"] if p["contactId"] in msg["contactIds"]]
                await s.send(bp.make_msg("contacts.photos", refId=msg["id"], size=msg["size"], photos=photos))
            elif t == "fs.list":
                await s.send(self._fs_listing(msg))
            elif t == "fs.pull":
                await self._fs_pull(s, msg)
            elif t in ("fs.mkdir", "fs.copy", "fs.delete"):
                err = self._fs_change(msg)
                await s.send(bp.make_msg("fs.changed", refId=msg["id"], **({"error": err} if err else {})))
            elif t in ("media.get", "media.albums.get", "media.thumbs.get", "media.pull"):
                await self._media(s, msg)
            elif t == "wallpaper.get":
                await self._wallpaper(s, msg)
            elif t == "mirror.start":
                if self.args.mirror_file:
                    w, _, h = self.args.mirror_size.partition("x")
                    await s.send(bp.make_msg("mirror.config", width=int(w), height=int(h), canControl=True))
                    if self._mirror_task:
                        self._mirror_task.cancel()
                    self._mirror_task = asyncio.ensure_future(self._stream_mirror(s, msg.get("fps") or 30))
                else:
                    await s.send(self._fixture("mirror.config"))
            elif t == "mirror.stop":
                if self._mirror_task:
                    self._mirror_task.cancel()
                    self._mirror_task = None
                    self.log("  mirroring stopped by the Mac")

    async def _clipboard_catchup(self, s: Session, peer_clip: dict | None):
        mine = self.last_clipboard
        if not mine or (peer_clip and peer_clip["hash"] == mine["hash"]):
            return
        if peer_clip is None or mine["ts"] > peer_clip["ts"] or (mine["ts"] == peer_clip["ts"] and self.role == "mac"):
            self.log("  my clipboard is newer than the peer's: sending it")
            msg = bp.make_msg("clipboard", text=mine["text"], hash=mine["hash"], origin=self.store.device_id)
            msg["ts"] = mine["ts"]
            await s.send(msg)

    @staticmethod
    def access_units(data: bytes) -> list[tuple[bool, bytes]]:
        """Split an Annex-B stream into access units at AUD NALs; (is_keyframe, bytes)."""
        starts, i = [], 0
        while True:
            j = data.find(b"\x00\x00\x01", i)
            if j < 0:
                break
            k = j - 1 if j > 0 and data[j - 1] == 0 else j
            starts.append((k, j + 3))
            i = j + 3
        units, cur, key = [], b"", False
        for n, (k, p) in enumerate(starts):
            end = starts[n + 1][0] if n + 1 < len(starts) else len(data)
            nal = data[k:end]
            nal_type = data[p] & 0x1F if p < len(data) else 0
            if nal_type == 9 and cur:
                units.append((key, cur)); cur, key = b"", False
            cur += nal
            key = key or nal_type == 5
        if cur:
            units.append((key, cur))
        return units

    async def _stream_mirror(self, s: Session, fps: int):
        units = self.access_units(Path(self.args.mirror_file).read_bytes())
        self.log(f"  streaming {len(units)} access units from {self.args.mirror_file} at {fps} fps")
        pts, n = 0, 0
        try:
            while s.state != "closed":
                for key, au in units:
                    await s.send(bp.make_msg("mirror.frame", keyframe=key, ptsUs=pts, payloadSize=len(au)), au)
                    pts += 1_000_000 // fps
                    n += 1
                    await asyncio.sleep(1 / fps)
        except asyncio.CancelledError:
            pass
        except Exception as e:
            self.log(f"  mirror stream ended: {e}")

    def _snapshot(self) -> dict:
        if self.role == "phone":
            snap = self._fixture("sync.snapshot")
        else:
            snap = bp.make_msg("sync.snapshot", notifications=[], dnd={"on": False})
        snap.pop("clipboard", None)
        if self.last_clipboard:
            snap["clipboard"] = {"hash": self.last_clipboard["hash"], "ts": self.last_clipboard["ts"]}
        return snap

    # -- sending (user commands) ----------------------------------------------
    def _fs_volumes(self) -> dict[str, tuple[Path, str, str]]:
        """Volume id -> (folder, label, kind): --fs-root is "primary", each --fs-volume ID=DIR an SD card."""
        vols = {"primary": (Path(self.args.fs_root), "Internal storage", "internal")}
        for spec in self.args.fs_volume or []:
            vid, _, d = spec.partition("=")
            vols[vid] = (Path(d), f"SD card {vid}", "sdcard")
        return vols

    def _fs_path(self, rel: str) -> Path | None:
        """PROTOCOL.md §6.11 path (volume id first), or None if it's not a valid path."""
        if self.args.fs_root is None:
            return None
        parts = rel.split("/") if rel else []
        if not parts or any(p in ("", ".", "..") for p in parts) or parts[0] not in self._fs_volumes():
            return None
        return self._fs_volumes()[parts[0]][0].joinpath(*parts[1:])

    def _fs_listing(self, msg: dict) -> dict:
        if self.args.fs_root is None:  # no real folder: the fixture, for whatever path was asked
            return self._fixture("fs.listing.volumes" if msg["path"] == "" else "fs.listing", refId=msg["id"], path=msg["path"])
        if msg["path"] == "":
            entries = []
            for vid, (d, label, kind) in self._fs_volumes().items():
                st = os.statvfs(d)
                entries.append({"name": vid, "dir": True, "size": 0, "modified": 0, "volume": {
                    "label": label, "kind": kind, "total": st.f_blocks * st.f_frsize, "free": st.f_bavail * st.f_frsize,
                    "writable": True}})
            return bp.make_msg("fs.listing", refId=msg["id"], path="", entries=entries)
        p = self._fs_path(msg["path"])
        if p is None or not p.is_dir():
            return bp.make_msg("fs.listing", refId=msg["id"], path=msg["path"], entries=[], error="not_found")
        entries = [{"name": c.name, "dir": c.is_dir(), "size": 0 if c.is_dir() else c.stat().st_size,
                    "modified": int(c.stat().st_mtime * 1000)} for c in sorted(p.iterdir()) if not c.is_symlink()]
        return bp.make_msg("fs.listing", refId=msg["id"], path=msg["path"], entries=entries)

    def _fs_change(self, msg: dict) -> str | None:
        """fs.mkdir / fs.copy / fs.delete in the --fs-root folders; returns the error code or None."""
        def inside(rel: str) -> Path | None:
            return self._fs_path(rel) if "/" in rel else None  # never a whole volume
        try:
            if msg["type"] == "fs.mkdir":
                p = inside(msg["path"])
                if p is None or not p.parent.is_dir():
                    return "not_found"
                if p.exists():
                    return "exists"
                p.mkdir()
                return None
            items = [inside(r) for r in msg["paths"]]
            if any(p is None or p.is_symlink() or not p.exists() for p in items):
                return "not_found"
            if msg["type"] == "fs.delete":
                for p in items:
                    shutil.rmtree(p) if p.is_dir() else p.unlink()
                return None
            dest = self._fs_path(msg["destDir"])
            if dest is None or not dest.is_dir():
                return "not_found"
            if any(p.is_dir() and (dest == p or p in dest.parents) for p in items):
                return "failed"
            for p in items:
                if msg["move"] and p.parent == dest:
                    continue
                target, n = dest / p.name, 1
                while target.exists():
                    target, n = dest / (f"{p.name} ({n})" if p.is_dir() else f"{p.stem} ({n}){p.suffix}"), n + 1
                if msg["move"]:
                    shutil.move(p, target)
                elif p.is_dir():
                    shutil.copytree(p, target)
                else:
                    shutil.copy2(p, target)
            return None
        except OSError as e:
            self.log(f"  {msg['type']} failed: {e}")
            return "failed"

    async def _fs_pull(self, s, msg: dict):
        p = self._fs_path(msg["path"]) if msg["path"].count("/") >= 1 else None  # never a whole volume
        if p is None or not p.exists():
            await s.send(bp.make_msg("fs.pulling", refId=msg["id"], files=0, bytes=0, error="not_found"))
            return
        files = [p] if p.is_file() else sorted(f for f in p.rglob("*") if f.is_file() and not f.is_symlink())
        await s.send(bp.make_msg("fs.pulling", refId=msg["id"], files=len(files), bytes=sum(f.stat().st_size for f in files)))
        for f in files:
            await self.files.sendfile(str(f), pull_id=msg["id"], rel_path=str(f.relative_to(p.parent)))

    # ---- photos & videos (§6.12): --media-dir DIR serves its files (sub-folders = albums), else fixtures

    def _media_items(self) -> list[tuple[dict, Path, str]]:
        """(MediaItem, file, album name), newest first."""
        root = Path(self.args.media_dir)
        out = []
        for n, f in enumerate(sorted(p for p in root.rglob("*") if p.is_file() and not p.name.startswith("."))):
            video = f.suffix.lower() in (".mp4", ".mov", ".3gp", ".mkv")
            album = f.parent.name if f.parent != root else "Camera"
            item = {"mediaId": ("v" if video else "i") + str(n + 1), "name": f.name,
                    "mime": "video/mp4" if video else ("image/png" if f.suffix.lower() == ".png" else "image/jpeg"),
                    "video": video, "size": f.stat().st_size, "taken": int(f.stat().st_mtime * 1000),
                    "width": 0, "height": 0, "albumId": str(abs(hash(album)) % 10**9)}
            if video:
                item["durationMs"] = 1000
            out.append((item, f, album))
        out.sort(key=lambda x: (x[0]["taken"], int(x[0]["mediaId"][1:])), reverse=True)
        return out

    # ---- wallpaper (§6.13): --wallpaper FILE.jpg serves that JPEG (its size given by --wallpaper-size), else permission_denied
    async def _wallpaper(self, s, msg: dict):
        base = dict(refId=msg["id"], screenWidth=1080, screenHeight=2340)
        if not self.args.wallpaper:
            await s.send(bp.make_msg("wallpaper", **base, error="permission_denied", payloadSize=0))
            return
        data = Path(self.args.wallpaper).read_bytes()
        w, _, h = self.args.wallpaper_size.partition("x")
        await s.send(bp.make_msg("wallpaper", **base, width=int(w), height=int(h), payloadSize=len(data)), data)

    async def _mac_wallpaper(self, s):
        data = Path(self.args.wallpaper).read_bytes()
        w, _, h = self.args.wallpaper_size.partition("x")
        await s.send(bp.make_msg("wallpaper.mac", width=int(w), height=int(h), payloadSize=len(data)), data)

    async def _media(self, s, msg: dict):
        t = msg["type"]
        if self.args.media_dir is None:  # fixtures
            if t == "media.get":
                await s.send(self._fixture("media", refId=msg["id"], hasMore=False))
            elif t == "media.albums.get":
                await s.send(self._fixture("media.albums", refId=msg["id"]))
            elif t == "media.thumbs.get":
                await s.send(bp.make_msg("media.thumbs", refId=msg["id"], size=msg["size"], thumbs=[], missing=msg["mediaIds"], payloadSize=0))
            elif t == "media.pull":
                await s.send(bp.make_msg("media.pulling", refId=msg["id"], files=0, bytes=0, error="not_found"))
            return
        items = self._media_items()
        if t == "media.get":
            view = [it for it, _, _ in items if msg.get("albumId") in (None, it["albumId"])
                    and msg.get("kind") in (None, "video" if it["video"] else "image")]
            off = msg.get("offset", 0)
            page = view[off:off + min(msg["limit"], 500)]
            await s.send(bp.make_msg("media", refId=msg["id"], items=page, hasMore=off + len(page) < len(view), total=len(view)))
        elif t == "media.albums.get":
            albums: dict[str, dict] = {}
            for it, _, name in items:
                a = albums.setdefault(it["albumId"], {"albumId": it["albumId"], "name": name, "count": 0, "coverId": it["mediaId"]})
                a["count"] += 1
            await s.send(bp.make_msg("media.albums", refId=msg["id"], albums=sorted(albums.values(), key=lambda a: -a["count"])))
        elif t == "media.thumbs.get":
            by_id = {it["mediaId"]: f for it, f, _ in items}
            thumbs, missing, payload = [], [], b""
            for mid in msg["mediaIds"][: 2 if msg["size"] == "large" else 24]:
                f = by_id.get(mid)
                data = f.read_bytes() if f and f.stat().st_size <= 200_000 else None  # the file itself stands in for a JPEG
                if data is None:
                    missing.append(mid)
                elif len(payload) + len(data) <= 960 * 1024:
                    thumbs.append({"mediaId": mid, "length": len(data)})
                    payload += data
            extra = {"missing": missing} if missing else {}
            await s.send(bp.make_msg("media.thumbs", refId=msg["id"], size=msg["size"], thumbs=thumbs, payloadSize=len(payload), **extra), payload)
        elif t == "media.pull":
            by_id = {it["mediaId"]: (it, f) for it, f, _ in items}
            chosen = [by_id[m] for m in dict.fromkeys(msg["mediaIds"]) if m in by_id]
            if not chosen:
                await s.send(bp.make_msg("media.pulling", refId=msg["id"], files=0, bytes=0, error="not_found"))
                return
            await s.send(bp.make_msg("media.pulling", refId=msg["id"], files=len(chosen), bytes=sum(f.stat().st_size for _, f in chosen)))
            for it, f in chosen:
                await self.files.sendfile(str(f), pull_id=msg["id"], rel_path=it["name"])

    def _fixture(self, name: str, **overrides) -> dict:
        path = bp.FIXTURES_DIR / f"{name}.json"
        msg = json.loads(path.read_text())
        msg["id"], msg["ts"] = bp.new_id(), bp.now_ms()
        msg.update(overrides)
        return msg

    def build_from_fixture(self, name: str, overrides: dict) -> tuple[dict, bytes]:
        msg = self._fixture(name, **overrides)
        t = msg["type"]
        if t in ("clipboard", "dnd.state"):
            msg.setdefault("origin", self.store.device_id)
            if "origin" not in overrides:
                msg["origin"] = self.store.device_id
        if t == "clipboard":
            msg["hash"] = bp.text_hash(msg["text"])
        payload = b""
        if "payloadSize" in msg:
            payload = random.randbytes(int(msg["payloadSize"]))
        return msg, payload

    async def send_message(self, msg: dict, payload: bytes = b""):
        t = msg["type"]
        spec = bp.message_spec(t) or {}
        d = spec.get("dir")
        if (d == "P>M" and self.role == "mac") or (d == "M>P" and self.role == "phone"):
            self.log(_c("33", f"  warning: {t} is {d}; you are the {self.role}"))
        if t == "clipboard":
            self.last_clipboard = {"hash": msg["hash"], "ts": msg["ts"], "text": msg["text"]}
        s = self.active
        connected = s is not None and s.state == "paired"
        if spec.get("ack"):
            self.queue[msg["id"]] = Pending(msg, payload, retry=bool(spec.get("queue")), ttl_ms=spec.get("ttlMs"))
            if not connected:
                if spec.get("queue"):
                    self.log(f"  offline: {t} queued (TTL {spec.get('ttlMs', 0) // 1000}s)")
                    return
                self._fail(msg["id"], "not connected")
                return
            self.queue[msg["id"]].sent = True
        elif not connected:
            self.log(f"  offline: {t} dropped")
            return
        await s.send(msg, payload)

    def _fail(self, msg_id: str, reason: str):
        pend = self.queue.pop(msg_id, None)
        if pend:
            if pend.msg["type"] != "file.chunk":
                self.log(_c("31", f"  FAILED: {pend.msg['type']} {msg_id[:8]} ({reason})"))
            self.emit("failed", (msg_id, reason))
            if pend.msg["type"].startswith("file."):
                self.files.on_ack(pend.msg, False, reason)

    @property
    def connected(self) -> bool:
        return self.active is not None and self.active.state == "paired"

    async def _ttl_loop(self):
        while self.running:
            await asyncio.sleep(1)
            for pid, pend in list(self.queue.items()):
                if pend.expired():
                    self._fail(pid, "expired")

    # -- interactive prompt ----------------------------------------------------
    HELP = """commands:
  list                        list fixtures
  send <fixture> [k=v ...]    send a fixture with fresh id/ts; k=v overrides fields (v parsed as JSON if possible)
                              e.g.  send clipboard text="hello from fakepeer"
                                    send notif.posted key=k1 title=Test
                                    send call.state state=active
  raw <json>                  send any JSON object (type required; id/ts added if missing)
  resend <id-prefix>          re-send a previously sent queued action with the SAME id (tests dedupe)
  sendfile <path>             send a file (resumes after reconnect); received files go to --files-dir
  files                       list transfers
  confirm | reject            answer a pairing request
  pair                        enter pairing mode (phone: also accept any Mac)
  forget                      delete all paired peers
  pause | unpause             (mac) disconnect the phone without unpairing / let it back in (§4.11)
  resume                      (phone) connect as if the user had tapped Reconnect (§4.11)
  drop                        close the connection now (tests reconnect)
  status                      connection, peer state, pending actions
  quit"""

    async def command(self, line: str):
        try:
            parts = shlex.split(line)
        except ValueError as e:
            self.log(f"parse error: {e}")
            return
        if not parts:
            return
        cmd, args = parts[0], parts[1:]
        if cmd == "help":
            print(self.HELP)
        elif cmd == "list":
            names = sorted(bp.load_fixtures())
            print("  " + "\n  ".join(names))
        elif cmd == "send" and args:
            overrides = {}
            for kv in args[1:]:
                k, _, v = kv.partition("=")
                try:
                    overrides[k] = json.loads(v)
                except json.JSONDecodeError:
                    overrides[k] = v
            if not (bp.FIXTURES_DIR / f"{args[0]}.json").exists():
                self.log(f"no fixture {args[0]!r} (try 'list')")
                return
            msg, payload = self.build_from_fixture(args[0], overrides)
            for err in bp.validate_message(msg, strict=False):
                self.log(_c("33", f"  schema warning: {err}"))
            await self.send_message(msg, payload)
        elif cmd == "raw" and args:
            try:
                msg = json.loads(line.split(None, 1)[1])
            except json.JSONDecodeError as e:
                self.log(f"bad JSON: {e}")
                return
            msg.setdefault("id", bp.new_id())
            msg.setdefault("ts", bp.now_ms())
            await self.send_message(msg)
        elif cmd == "sendfile" and args:
            await self.files.sendfile(" ".join(args))
        elif cmd == "files":
            for row in self.files.status() or ["(no transfers)"]:
                self.log(row)
        elif cmd == "resend" and args:
            for pid, pend in self.queue.items():
                if pid.startswith(args[0]):
                    if self.active and self.active.state == "paired":
                        await self.active.send(pend.msg, pend.payload)
                    return
            self.log("no pending action with that id (only unacked actions can be re-sent)")
        elif cmd == "confirm":
            await self.confirm_pairing()
        elif cmd == "reject":
            await self.reject_pairing()
        elif cmd == "pair":
            self.pairing_mode = True
            self.version_mismatch = False
            self.banner("pairing mode ON")
            if self.role == "mac":
                self._new_qr()
            self.kick.set()
        elif cmd == "forget":
            self.store.forget()
            self.log("forgot all paired peers")
        elif cmd == "pause":
            self.paused = True
            self.log("paused: the phone stays disconnected until 'unpause' or its user reconnects")
            if self.active:
                await self.active.send(bp.make_msg("error", code="paused", message="Disconnected on the Mac"))
                await self.active.close("paused")
        elif cmd == "unpause":
            self.paused = False
        elif cmd == "resume":
            self.resume = True
            self.kick.set()
        elif cmd == "drop":
            if self.active:
                await self.active.close("dropped by user")
            else:
                self.log("not connected")
        elif cmd == "status":
            s = self.active
            self.log(f"me: {self.role} '{self.store.name}' {self.store.device_id}  pairing_mode={self.pairing_mode}")
            self.log(f"session: {s.state + ' with ' + s.peer_name + ' @ ' + s.addr if s else 'none'}")
            self.log(f"peer view: {json.dumps(short({k: v for k, v in self.peer_view.items() if k not in ('type', 'id', 'ts', 'notifications')}, False))}")
            self.log(f"peer notifications: {len(self.notifications)}  pending actions: {len(self.queue)}")
            for pid, pend in self.queue.items():
                self.log(f"  {pid[:8]} {pend.msg['type']} sent={pend.sent} retry={pend.retry}")
        elif cmd in ("quit", "exit"):
            self.running = False
        else:
            self.log("unknown command (type 'help')")


async def prompt_loop(peer: Peer):
    try:
        import readline  # noqa: F401  (history / line editing)
    except Exception:
        pass
    while peer.running:
        try:
            line = await asyncio.to_thread(input, "")
        except EOFError:
            return
        line = line.strip()
        if line and not sys.stdin.isatty():
            peer.log(f"> {line}")          # echo piped commands so logs read like a session
        await peer.command(line)


def parse_args(argv=None):
    ap = argparse.ArgumentParser(description="Fake Xync peer for testing (see PROTOCOL.md)")
    ap.add_argument("--as", dest="role", choices=["mac", "phone"], required=True)
    ap.add_argument("--pair", action="store_true", help="start in pairing mode")
    ap.add_argument("--auto-confirm", action="store_true", help="confirm the pairing code automatically")
    ap.add_argument("--name", help="device name to show the other app")
    ap.add_argument("--port", type=int, default=bp.TCP_PORT, help="(mac) TCP port to listen on")
    ap.add_argument("--beacon-port", type=int, default=bp.BEACON_PORT)
    ap.add_argument("--connect", metavar="HOST:PORT", help="(phone) manual address; skips discovery")
    ap.add_argument("--qr", metavar="URI", help="(phone) pair with the Mac in this xync://pair QR code (§4.12)")
    ap.add_argument("--qr-host", action="append", metavar="IP", help="(mac) address to put in the QR code (default: this machine's IPv4s)")
    ap.add_argument("--no-beacon", action="store_true")
    ap.add_argument("--no-bonjour", action="store_true")
    ap.add_argument("--state", help="state directory (default ~/.xync-fakepeer/<role>)")
    ap.add_argument("--ephemeral", action="store_true", help="fresh identity, nothing saved")
    ap.add_argument("--ack", choices=["ok", "fail", "none"], default="ok", help="how to answer actions")
    ap.add_argument("--fs-volume", action="append", metavar="ID=DIR", help="(phone) an extra volume (SD card) for fs.*")
    ap.add_argument("--wallpaper", help="(phone) answer wallpaper.get (§6.13) with this JPEG (else permission_denied); (mac) send it as wallpaper.mac")
    ap.add_argument("--wallpaper-size", default="369x800", help="WxH of the --wallpaper JPEG")
    ap.add_argument("--media-dir", help="(phone) answer media.* (§6.12) from the files in this folder (sub-folders = albums; files ≤ 200 KB double as thumbnails)")
    ap.add_argument("--fs-root", help="(phone) answer fs.list / fs.pull with this folder as the \"primary\" volume (else fs.list answers fixtures)")
    ap.add_argument("--no-auto-respond", action="store_true", help="(phone) don't answer sms.*.get / calls.log.get / contacts.get / fs.* / mirror.start")
    ap.add_argument("--protocol-version", type=int, default=bp.PROTOCOL_VERSION, help="lie about the version")
    ap.add_argument("--ping-idle", type=float, default=bp.PING_IDLE)
    ap.add_argument("--silence-timeout", type=float, default=bp.SILENCE_TIMEOUT)
    ap.add_argument("--show-ping", action="store_true", help="also print ping/pong")
    ap.add_argument("--full", action="store_true", help="don't truncate long strings")
    ap.add_argument("--quiet", action="store_true", help="don't print messages")
    ap.add_argument("--no-validate", dest="validate", action="store_false", help="don't schema-check received messages")
    ap.add_argument("--no-prompt", action="store_true", help="no interactive prompt (run until Ctrl-C)")
    ap.add_argument("--files-dir", help="where received files go (default <state>/files)")
    ap.add_argument("--mirror-file", help="(phone) Annex-B H.264 file streamed as mirror.frame on mirror.start (ffmpeg ... -x264-params aud=1:repeat-headers=1 -f h264)")
    ap.add_argument("--mirror-busy-once", action="store_true", help="(phone) answer the first mirror.start with busy")
    ap.add_argument("--mirror-size", default="320x640", help="(phone) WxH reported in mirror.config for --mirror-file")
    ap.add_argument("--drop-after-chunks", type=int, default=0, help="close the connection once after N file chunks (tests resume)")
    return ap.parse_args(argv)


async def amain():
    args = parse_args()
    peer = Peer(args)
    await peer.start()
    print("type 'help' for commands")
    try:
        if not args.no_prompt:
            await prompt_loop(peer)       # also works with piped stdin: `printf 'confirm\n' | fakepeer ...`
        while peer.running and (args.no_prompt or not sys.stdin.isatty()):
            await asyncio.sleep(1)        # piped input ended (or --no-prompt): keep running until quit/Ctrl-C
    finally:
        await peer.stop()


if __name__ == "__main__":
    try:
        asyncio.run(amain())
    except KeyboardInterrupt:
        pass
