"""Reference file-transfer engine (PROTOCOL.md §6.5) used by fakepeer.

Both directions: auto-accept, 256 KiB chunks, at most 32 unacked, sha256 check, resume after
reconnect from the receiver's real on-disk size. `--drop-after-chunks N` in fakepeer closes the
connection once after N chunks (sent or received) to exercise resume.
"""
from __future__ import annotations

import asyncio
import hashlib
import mimetypes
from pathlib import Path

import xyncproto as bp

CHUNK = 256 * 1024
WINDOW = 32  # PROTOCOL.md §6.5


def sanitize(name: str) -> str:
    cleaned = "".join(ch for ch in name if ch >= " " and ch not in "/\\:").strip().lstrip(".")[:200]
    return cleaned or "file"


def file_sha256(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def unique_path(directory: Path, name: str) -> Path:
    p = directory / name
    stem, suffix = Path(name).stem, Path(name).suffix
    n = 1
    while p.exists():
        p = directory / f"{stem} ({n}){suffix}"
        n += 1
    return p


class Files:
    def __init__(self, peer, directory: Path, drop_after_chunks: int = 0):
        self.peer = peer
        self.dir = directory
        self.incoming = directory / ".incoming"
        self.incoming.mkdir(parents=True, exist_ok=True)
        self.outs: dict[str, dict] = {}
        self.ins: dict[str, dict] = {}
        self.drop_after = drop_after_chunks
        self.chunk_count = 0
        self.dropped = False

    def log(self, text: str):
        self.peer.log(f"  [files] {text}")

    # ------------------------------------------------------------------ sending
    async def sendfile(self, path: str, pull_id: str | None = None, rel_path: str | None = None) -> str | None:
        p = Path(path).expanduser()
        if not p.is_file():
            self.log(f"no such file: {p}")
            return None
        fid = bp.new_id()
        mime = mimetypes.guess_type(p.name)[0] or "application/octet-stream"
        self.outs[fid] = {"path": p, "name": p.name, "size": p.stat().st_size, "mime": mime, "accepted": False,
                          "next": 0, "confirmed": 0, "inflight": {}, "done_sent": False, "state": "waiting",
                          "extra": {k: v for k, v in (("pullId", pull_id), ("relPath", rel_path)) if v is not None}}
        self.log(f"offering {p.name} ({p.stat().st_size} bytes) id {fid[:8]}")
        await self._offer(fid)
        return fid

    async def _offer(self, fid: str):
        o = self.outs[fid]
        await self.peer.send_message(bp.make_msg("file.offer", fileId=fid, name=o["name"], size=o["size"], mime=o["mime"], **o.get("extra", {})))

    async def pump(self, fid: str):
        o = self.outs.get(fid)
        if not o:
            return
        while o["state"] == "active" and o["accepted"] and len(o["inflight"]) < WINDOW and o["next"] < o["size"]:
            if not self.peer.connected:
                return
            off = o["next"]
            ln = min(CHUNK, o["size"] - off)
            with open(o["path"], "rb") as f:
                f.seek(off)
                data = f.read(ln)
            o["next"] += ln
            m = bp.make_msg("file.chunk", fileId=fid, offset=off, payloadSize=len(data))
            o["inflight"][m["id"]] = off + ln
            try:
                await self.peer.send_message(m, data)
            except (ConnectionError, OSError, Exception):  # connection dropped: resume after reconnect
                o["inflight"].pop(m["id"], None)
                o["next"] = min(o["next"], off)
                return
            await self._count_chunk()
        if o["state"] == "active" and o["accepted"] and o["next"] >= o["size"] and not o["inflight"] and not o["done_sent"]:
            o["done_sent"] = True
            o["state"] = "verifying"
            await self.peer.send_message(bp.make_msg("file.done", fileId=fid, sha256=file_sha256(o["path"])))

    async def _count_chunk(self):
        self.chunk_count += 1
        if self.drop_after and not self.dropped and self.chunk_count >= self.drop_after and self.peer.active:
            self.dropped = True
            self.log(f"dropping the connection after {self.chunk_count} chunks (--drop-after-chunks)")
            await self.peer.active.close("dropped mid-transfer (test)")

    def on_ack(self, msg: dict, ok: bool, error: str | None):
        t, fid = msg["type"], msg.get("fileId")
        o = self.outs.get(fid)
        if not o:
            return
        if t == "file.chunk":
            if ok:
                end = o["inflight"].pop(msg["id"], None)
                if end and end > o["confirmed"]:
                    o["confirmed"] = end
                asyncio.ensure_future(self.pump(fid))
            elif error == "bad_offset":
                o["inflight"].clear()
                o["accepted"] = False
                asyncio.ensure_future(self._offer(fid))
            else:
                o["inflight"].clear()
        elif t == "file.done":
            if ok:
                o["state"] = "done"
                self.log(f"sent {o['name']} OK")
                self.peer.emit("file_sent", fid)
            elif error not in ("disconnected", "not connected"):
                o["state"] = "failed"
                self.log(f"sending {o['name']} FAILED ({error})")
                self.peer.emit("file_failed", (fid, error))
        elif t == "file.offer" and not ok and error == "expired" and not o["accepted"]:
            o["state"] = "failed"
            self.peer.emit("file_failed", (fid, error))

    async def on_session_start(self):
        for fid, o in self.outs.items():
            if o["accepted"] and o["state"] == "active" and not o["done_sent"]:
                o["inflight"].clear()
                o["accepted"] = False
                self.log(f"re-offering {o['name']} to resume")
                await self._offer(fid)

    # ------------------------------------------------------------------ messages
    async def on_message(self, msg: dict, payload: bytes):
        """Returns (ok, error) for the ack."""
        t, fid = msg["type"], msg.get("fileId")
        if t == "file.offer":
            i = self.ins.get(fid)
            if i and i["state"] == "done":
                return True, None
            part = self.incoming / f"{fid}.xyncpart"
            have = part.stat().st_size if part.exists() else 0
            if have > msg["size"]:
                part.unlink()
                have = 0
            self.ins[fid] = {"name": sanitize(msg["name"]), "size": msg["size"], "part": part, "state": "active"}
            self.log(f"receiving {msg['name']} ({msg['size']} bytes)" + (f", resuming at {have}" if have else "")
                     + (f" for folder {msg['destDir']!r}" if "destDir" in msg else ""))
            asyncio.ensure_future(self.peer.send_message(bp.make_msg("file.accept", fileId=fid, offset=have)))
            return True, None
        if t == "file.chunk":
            i = self.ins.get(fid)
            if not i or i["state"] != "active":
                return False, "not_found"
            have = i["part"].stat().st_size if i["part"].exists() else 0
            if msg["offset"] != have:
                return False, "bad_offset"
            with open(i["part"], "ab") as f:
                f.write(payload)
            await self._count_chunk()
            return True, None
        if t == "file.done":
            i = self.ins.get(fid)
            if not i:
                return False, "not_found"
            if i["state"] == "done":
                return True, None
            if not i["part"].exists() or i["part"].stat().st_size != i["size"]:
                return False, "bad_offset"
            if file_sha256(i["part"]) != msg["sha256"]:
                i["part"].unlink()
                i["state"] = "failed"
                return False, "sha256_mismatch"
            final = unique_path(self.dir, i["name"])
            i["part"].rename(final)
            i["state"] = "done"
            self.log(f"received {i['name']} -> {final}")
            self.peer.emit("file_received", str(final))
            return True, None
        if t == "file.accept":
            o = self.outs.get(fid)
            if not o:
                return False, "not_found"
            if o["state"] == "done":
                return True, None
            o.update(accepted=True, next=msg["offset"], confirmed=msg["offset"], done_sent=False, state="active")
            o["inflight"].clear()
            self.log(f"{o['name']} accepted at offset {msg['offset']}")
            asyncio.ensure_future(self.pump(fid))
            return True, None
        if t == "file.reject":
            if fid in self.outs:
                self.outs[fid]["state"] = "failed"
            return True, None
        if t == "file.cancel":
            if fid in self.outs:
                self.outs[fid]["state"] = "cancelled"
            i = self.ins.get(fid)
            if i and i["state"] == "active":
                i["state"] = "cancelled"
                i["part"].unlink(missing_ok=True)
            return True, None
        return True, None

    def status(self) -> list[str]:
        rows = []
        for fid, o in self.outs.items():
            rows.append(f"-> {o['name']} {o['confirmed']}/{o['size']} {o['state']}")
        for fid, i in self.ins.items():
            have = i["part"].stat().st_size if i["part"].exists() else i["size"]
            rows.append(f"<- {i['name']} {have}/{i['size']} {i['state']}")
        return rows
