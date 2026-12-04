# Xync Protocol — v1

**This file is the single source of truth** for the Android app (`android/`), the
Mac app (`mac/`) and the test tools (`tools/`). To change a message:

1. edit this file (and `protocol/schema.json`, its machine-readable mirror),
2. update or add fixtures in `protocol/fixtures/` (and vectors if crypto/framing changed),
3. run `tools/.venv/bin/python tools/check_protocol.py`,
4. update **both** apps in the same change.

`protocolVersion` = **1**. Bump it for any change that an older peer cannot ignore safely.

Keywords MUST / SHOULD / MAY are used as in RFC 2119.

---

## 1. Conventions

| Item | Rule |
|---|---|
| Device identity | `deviceId` (UUID) + long-term X25519 public key. **Never** an IP address. IPs are hints only. |
| UUIDs | Lowercase, hyphenated, 36 chars (`3f2b…-…`). Swift: `UUID().uuidString.lowercased()`. |
| Timestamps | Integer unix time in **milliseconds** (int64). |
| Binary in JSON | Standard base64 (RFC 4648 §4) **with padding, no line breaks**. Android: `java.util.Base64.getEncoder()` (not `android.util.Base64.DEFAULT`, which wraps lines). |
| Hashes in JSON | `sha256` and `hash` fields are **lowercase hex** (64 chars). |
| Optional fields | **Omitted** when absent. Never send `null`. Receivers MUST accept a missing optional field. |
| Unknown fields | Receivers MUST ignore unknown fields. |
| Unknown `type` | Receivers MUST ignore (and log) messages with an unknown `type`. No ack. |
| Text | UTF-8. |
| Platforms | `platform` is `"macos"` or `"android"`. |

### 1.1 Message envelope

Every JSON message is one object with these fields plus its own fields (flat, no nesting envelope):

| Field | Type | Meaning |
|---|---|---|
| `type` | string | Message type, e.g. `notif.posted` |
| `id` | uuid | Unique per message. A **retried** action keeps its original `id`. |
| `ts` | int64 | Sender's clock when the message (or the action) was created, ms |

Example: `{"type":"ping","id":"6c0c5a59-6f1e-4d1f-9a43-0e6f1f2a7b10","ts":1764432000000}`

### 1.2 Roles

* **Mac = server** (`platform: "macos"`), listens on TCP.
* **Phone = client** (`platform: "android"`), discovers and connects.

---

## 2. Discovery

### 2.1 Mac (server)

* TCP listener on port **52100**. If busy, listen on any free port and advertise the real port.
  (52100 is inside macOS's ephemeral range 49152–65535, so an unrelated outgoing socket can
  occasionally hold it. The fallback is required, and the phone must always use the
  advertised port, never assume 52100.)
* Bonjour/mDNS service type **`_xync._tcp`**, instance name = Mac's display name,
  TXT record: `id=<macDeviceId>`, `v=<protocolVersion>`.
* UDP beacon every **2 s** to `255.255.255.255:52101` **and** to the directed broadcast
  address of every up IPv4 interface (e.g. `192.168.43.255`), so it also reaches the
  phone when the Mac is on the phone's hotspot. Payload (UTF-8 JSON, one datagram):

  ```json
  {"xync":1,"id":"<macDeviceId>","port":52100,"v":1,"name":"Aditya's MacBook Pro"}
  ```

  `xync` is the beacon format version (always `1`), `v` is `protocolVersion`, `name` is optional.
* On any network path change (NWPathMonitor) and on wake (NSWorkspace `didWakeNotification`):
  restart listener, Bonjour and beacon.

### 2.2 Phone (client)

* Discovers via **NsdManager** (`_xync._tcp`) **and** UDP beacons on port 52101
  (holding a `WifiManager.MulticastLock`).
* A discovery result is accepted only if its `id` equals the paired Mac's `deviceId`,
  or, in **pairing mode**, from any Mac (the user picks the Mac by name).
* Candidate order: (1) the paired Mac's address from a discovery result seen in the last
  6 s, (2) the cached last-working `host:port`, (3) older discovery results, (4) the optional
  manual address from Settings. TCP connect timeout 3 s per candidate.
* A socket to a LAN address is bound to the Wi-Fi/Ethernet network that owns that subnet
  (`Network.socketFactory`), so it works even when Android's default network is cellular
  (Wi-Fi without internet). Hotspot clients need no binding.
* On network change (`ConnectivityManager.NetworkCallback`): close the socket, reset
  backoff to 1 s, rediscover immediately. A "change" is a Wi-Fi/Ethernet/VPN network
  appearing or disappearing or its IPv4 addresses changing, or the hotspot turning on or off.
  Signal-strength updates and IPv6 address churn are not changes.
* **Mac moved:** while connected, if beacons from the paired Mac arrive from a new address
  and its current address has sent nothing for 4.5 s (two missed beacons), close and
  reconnect to the new address at once instead of waiting for the 30 s silence timeout.
  (A Mac on two interfaces keeps both addresses fresh, so it doesn't flip-flop.)
* Reconnect backoff: 1, 2, 4, 8, 16, 30, 30… s. Reset to 1 s on network change, on a newly
  seen beacon from the paired Mac, or after a connection that reached a **paired session**.
  A connection that ends in `not_paired` (or any other error before pairing) does **not**
  reset it, so a rejected phone backs off instead of retrying every second.
* **Refused** (`not_paired` or `paused`): beacons don't trigger a retry. The phone tries every 5 s
  for 5 minutes (so "Pair new phone" or "Connect" on the Mac works without touching the phone),
  then every 30 s. A network change or the user tapping Reconnect tries at once.
* After a `version_mismatch`, stop reconnecting until a beacon/TXT advertises a matching
  `v`, or the user taps Retry.

---

## 3. Transport framing

One TCP connection. Enable TCP keepalive. Everything on the wire is a sequence of frames:

```
wire frame  = len:uint32_be || body          (len = byte length of body)
```

* `len` MUST be ≤ **1,048,576** (1 MiB). A larger `len` = protocol error → close.
* Before the handshake completes, `body` is a **plaintext inner frame** (max 16 KiB).
* After the handshake, `body` = ChaCha20-Poly1305 **ciphertext ‖ 16-byte tag** of an inner frame.

```
inner frame = jsonLen:uint32_be || json (UTF-8) || payload
```

* If the JSON has `"payloadSize": N`, exactly `N` raw bytes follow the JSON; otherwise there are
  no bytes after the JSON. Any mismatch = protocol error → close.
* Largest payload that fits: 1,048,576 − 16 (tag) − 4 − jsonLen. File chunks are 256 KiB.

---

## 4. Handshake & security

Crypto: X25519, SHA-256, HKDF-SHA256 (RFC 5869), ChaCha20-Poly1305 (IETF, RFC 8439).
Mac: CryptoKit. Android: BouncyCastle (`bcprov`). Python: `cryptography`. Outputs are
byte-identical; `protocol/vectors/` proves it.

### 4.1 Long-term identity (generated once)

* `deviceId` (UUID v4) and an X25519 identity key pair.
* Mac: Keychain. Android: EncryptedSharedPreferences.
* Keys on the wire are the **raw 32-byte** X25519 public key, base64.

### 4.2 Message order

```
Phone (client)                                   Mac (server)
  ── TCP connect ─────────────────────────────────▶
  ── hello.commit {commit} ───────────────────────▶   commit = SHA-256(canon(phoneHello))
  ◀─────────────────────────────────── hello (mac) ──
  ── hello (phone) ───────────────────────────────▶   Mac checks SHA-256(canon(phoneHello)) == commit
  both: check versions, derive keys
  ════════ everything below is encrypted ═══════════
  paired peer:   both send sync.snapshot, then queued actions
  pairing:       both send pair.request → show 6-digit code → pair.confirm / pair.reject
                 (QR code: the phone's pair.request carries a proof; no code is shown, §4.12)
```

* Each connection uses a **fresh ephemeral** X25519 key pair on each side.
* The Mac MUST NOT send its `hello` before receiving `hello.commit`.
* The phone MUST send `hello.commit` as its first frame and `hello` only after receiving the Mac's `hello`.
* The whole handshake (TCP connect → keys derived) MUST finish within **10 s**, else close.
* Encrypted frames MAY follow a `hello` immediately in the same TCP write.
* `hello.commit`, `hello` and `error` are **frozen across protocol versions** so that a
  version mismatch can always be detected and reported.

> **Why `hello.commit`?** It is not in the original brief; it was added so that a 6-digit
> code is meaningful. Without it, an active attacker in the middle of the pairing
> could try about 10⁶ throwaway keys in milliseconds until both sides show the same
> code. Because the phone commits to its hello before it sees the Mac's random
> ephemeral key, an attacker's code matches by chance only (1 in 10⁶). It costs no
> extra round trip: the phone speaks first anyway.

### 4.3 Hello messages

```json
{"type":"hello","id":"…","ts":…,
 "deviceId":"…","name":"…","platform":"android","protocolVersion":1,
 "identityPub":"<b64 32 bytes>","ephemeralPub":"<b64 32 bytes>"}
```

`name` MUST be valid Unicode, 1–64 characters.

### 4.4 Canonical hello (`canon`)

`canon(hello)` is a UTF-8 JSON object holding **exactly these six fields in this
order** (the alphabetical order), with no whitespace:

```
{"deviceId":<s>,"ephemeralPub":<s>,"identityPub":<s>,"name":<s>,"platform":<s>,"protocolVersion":<int>}
```

* `type`, `id`, `ts` and any unknown fields are **not** included.
* `<int>`: decimal, no leading zeros, no sign, no exponent.
* `<s>` (string escaping, same as RFC 8785/JCS): `"` → `\"`, `\` → `\\`,
  U+0008 → `\b`, U+0009 → `\t`, U+000A → `\n`, U+000C → `\f`, U+000D → `\r`,
  every other code point < U+0020 → `\u00xx` (**lowercase** hex), **everything else
  is copied as literal UTF-8** (including `/`, non-ASCII and emoji; no `\u` escapes).
* Both apps MUST implement this with a small writer of their own, not by passing the
  hello through a general JSON encoder (Swift's `JSONEncoder` escapes `/`, for example).
  The receiver builds `canon` from the values it **decoded** from the peer's hello.

Vectors: `protocol/vectors/canonical.json`.

### 4.5 Key derivation

Let *low* / *high* be the two hellos ordered by `deviceId` (byte-wise comparison of the
lowercase strings).

```
transcript  = SHA-256( "[" || canon(low) || "," || canon(high) || "]" )      32 bytes
dhEph       = X25519(myEphemeralPriv, peerEphemeralPub)                       32 bytes
dhId        = X25519(myIdentityPriv,  peerIdentityPub)                        32 bytes
ikm         = dhEph || dhId                                                   64 bytes
keyMacToPhone = HKDF-SHA256(ikm, salt = transcript, info = "xync v2 mac->phone", L = 32)
keyPhoneToMac = HKDF-SHA256(ikm, salt = transcript, info = "xync v2 phone->mac", L = 32)
```

* Info strings are ASCII, exactly as written (`->` is hyphen + greater-than). "v2" is the
  app generation (Xync v2), unrelated to `protocolVersion`.
* If either X25519 output is all zeros, abort (CryptoKit / BouncyCastle / `cryptography`
  raise on this already).
* The Mac encrypts with `keyMacToPhone` and decrypts with `keyPhoneToMac`; the phone the opposite.

### 4.6 Encryption

* ChaCha20-Poly1305, empty AAD.
* Nonce (12 bytes) = `00 00 00 00 || counter:uint64_be`, i.e. the counter as a 96-bit
  big-endian integer. Separate counter per direction, starting at **0** for the first
  encrypted frame and +1 per frame.
* Wire body = ciphertext ‖ tag (16 bytes). Do **not** send CryptoKit's `combined`
  (it prepends the nonce).
* Decryption failure (bad tag, wrong counter, truncated frame) → close the connection immediately.
* The peer is **authenticated** only once its first encrypted frame decrypts. Since
  `dhId` is in the keys, only the holder of the expected identity key can produce it.

### 4.7 Paired vs pairing session

After hellos, each side classifies the peer **on its own**:

| Peer in my paired list with same `deviceId` **and** `identityPub` | My pairing mode | Result |
|---|---|---|
| yes | — | **paired session**: send `sync.snapshot` |
| yes, but the Mac's user disconnected it (Mac only) | — | **held**: see §4.11 |
| no | on | **pairing session**: send `pair.request` |
| no | off | send `error {code:"not_paired"}` (encrypted) and close |

* A known `deviceId` with a different `identityPub` counts as **unknown**.
* If a side in a paired session receives `pair.request`, the peer has lost its pairing:
  switch to a pairing session (show the code, require the user to confirm).
* In a pairing session only `pair.*`, `ping`, `pong`, `error` are processed. Anything
  else is ignored.
* Pairing mode: Mac → turned on by "Pair new phone", lasts 120 s. Phone → on whenever it
  has no paired Mac, or when the user taps "Pair".

### 4.8 Pairing

* Code = `uint32_be(transcript[0..4]) mod 1,000,000`, rendered as 6 digits with leading
  zeros (e.g. `004211`). Both apps show it.
* The user compares and taps **Confirm** (→ `pair.confirm`) or **Reject** (→ `pair.reject`).
* A side stores the peer (`deviceId`, `identityPub`, `name`, `platform`) only when it
  has **both** confirmed locally **and** received the peer's `pair.confirm`. It then
  sends `sync.snapshot`; the session is now a paired session.
* Pairing replaces any previous record with the same `deviceId`. The phone keeps exactly
  one paired Mac; the Mac MAY keep several phones.
* Timeout 120 s without completion → `error {code:"pairing_timeout"}`, close.
* `pair.reject` from either side → both close, show "Pairing rejected".
* With a QR code (§4.12) neither side shows the code: both confirm on their own.

### 4.9 Version mismatch

If `hello.protocolVersion` ≠ mine: send `error {code:"version_mismatch"}`, close, and
show **"Update the other app"**. Do not auto-reconnect (see §2.2). Because hellos are
always exchanged in full, both sides can detect this.

### 4.10 One connection per device

When a new connection from a paired `deviceId` becomes authenticated, the Mac sends
`error {code:"replaced"}` on the old one (encrypted) and closes it.

### 4.11 Disconnecting without unpairing

* **On the Mac:** "Disconnect" sends `error {code:"paused"}` (encrypted), closes, and remembers the
  phone's `deviceId` as paused (also after a restart). "Connect", pairing again or removing the phone clears it.
* A paused phone that connects is **held**: the Mac sends nothing and looks at the phone's first
  encrypted frame. `session.resume` → no longer paused, paired session as usual. `pair.request` (the
  phone's user removed the Mac and asks again) → pairing as in §4.7. Anything else → `error {code:"paused"}`, close.
* `session.resume` is the phone's first frame, before its `sync.snapshot`, only when the user just
  asked to connect on the phone (not on automatic reconnects). A Mac that hasn't paused the phone ignores it.
* **On the phone** (Quick Settings tile, Settings): it just closes and stops connecting until the
  user reconnects there. No message is needed.

### 4.12 Pairing with a QR code

While the Mac is in pairing mode it shows a QR code. Scanning it lets the phone pair without
comparing codes, and connect even when discovery doesn't work. It is **stronger** than the 6-digit
code: the phone checks the Mac's whole identity key, and the Mac checks a 128-bit secret.

**The QR code** holds one URI (no spaces; `n` percent-encoded as UTF-8):

```
xync://pair?v=1&id=<macDeviceId>&n=<name>&k=<identityPub>&s=<secret>&a=<host:port>[,<host:port>…]
```

| Param | Meaning |
|---|---|
| `v` | QR format version, always `1` (not `protocolVersion`) |
| `id` | the Mac's `deviceId` |
| `n` | the Mac's display name, for the phone's screen only |
| `k` | the Mac's identity public key: 32 bytes, **base64url without padding** |
| `s` | the pairing secret: 16 random bytes, **base64url without padding** |
| `a` | the Mac's IPv4 addresses with the listening port, comma-separated, most likely first (no loopback, no 169.254.x.x) |

* The Mac makes a new `s` each time pairing mode starts, and forgets it when pairing mode ends
  (paired, cancelled, or the 120 s are up). A QR code therefore works once, and only while it is on screen.
* An app that receives the URI from anywhere but its own scanner (for example the system camera)
  asks the user before connecting.

**Phone**, after scanning:

1. Connects to the addresses in `a` in order (3 s each), then to any discovery result whose `id` matches.
2. After the hellos (§4.2), checks that the Mac's `deviceId` = `id` **and** `identityPub` = `k`.
   Otherwise it closes without sending anything more ("That's not the Mac with the QR code").
3. Its `pair.request` carries `proof` (below), and it sends `pair.confirm` right after it, without
   showing the code: the key check already proved it's the right Mac.

```
proof = base64( HMAC-SHA256( key = s, data = "xync v2 qr-pair" || transcript ) )
```

`transcript` is the 32-byte hash of §4.5; the data string is ASCII, exactly as written. Binding the
proof to the transcript means it can't be replayed on another connection.

**Mac**, in a pairing session, when the phone's `pair.request` arrives:

| `proof` | Mac does |
|---|---|
| present, and equals the proof computed from its current `s` | confirms on its own (`pair.confirm`), shows no code |
| present, but no current `s` or a different value | `pair.reject {reason:"qr_invalid"}`, close. The phone shows "This QR code has expired" |
| absent | the 6-digit code flow of §4.8 |

* The Mac shows the code only once the phone's `pair.request` has arrived without `proof`
  (or 2 s after the session started), so a QR pairing never flashes a code.
* A QR from a Mac that's no longer in pairing mode ends in `not_paired` (§4.7); the phone shows
  "This QR code has expired".

Vectors: `protocol/vectors/handshake.json` (`qr` in each case).

---

## 5. Session rules

### 5.1 Liveness

* Send `ping` after 10 s without sending anything; answer every `ping` with `pong`.
* Any received frame counts as life. **30 s** without receiving anything → close and reconnect.

### 5.2 Actions, acks, retry queue

An **action** is a message the receiver must confirm with
`ack {refId, ok, error?}`. The ack is sent **after** the action was carried out
(or failed). Per-type behaviour (also in `schema.json`):

| Type | Ack | Queued & retried after reconnect | TTL |
|---|---|---|---|
| `call.action`, `call.dial` | yes | yes | 10 s |
| `sms.send` | yes | yes | 10 min |
| `sms.read`, `calls.read` | yes | yes | 24 h |
| `notif.reply`, `notif.dismiss`, `dnd.set` | yes | yes | 2 min |
| `file.offer`, `file.accept`, `file.reject`, `file.done`, `file.cancel` | yes | yes | 2 min |
| `file.chunk` | yes (flow control) | **no**, resume handles it (§6.3) | — |
| `mirror.start` | yes | no (fails at once if offline) | 60 s |

* The sender keeps unacked actions in an ordered queue. After a reconnect it sends
  `sync.snapshot` first, then re-sends queued actions **in order with their original `id`**.
* An action whose TTL (measured from its `ts`) passes without an ack is removed from
  the queue and shown as **failed** in the UI.
* An ack MAY be sent later than other messages (e.g. `file.done` is acked only after the file
  was hashed); receivers match acks by `refId`, not by order.
* `ack.error` codes: `failed`, `not_found`, `permission_denied`, `unsupported`,
  `rejected`, `expired`, `bad_offset`, `sha256_mismatch`, `busy`.

### 5.3 Dedupe

* Receivers remember the last **1000** message ids (excluding the high-rate
  `mirror.frame`, `file.chunk`, `input.*`, `ping`, `pong`, so these never push action ids out).
* A duplicate is not processed again. **If it is an action, the receiver re-sends the
  ack it sent the first time** (keep the ack result with the id), because the original ack
  may have been lost in the disconnect.

### 5.4 `sync.snapshot`

Sent by both sides first thing in every paired session (and right after pairing).
The receiver **replaces** its whole view of the peer with it. A side MAY send another
`sync.snapshot` later in the session when a state source becomes available (e.g. the user
just granted notification access); the receiver handles it exactly like the first one.

| Field | Phone sends | Mac sends |
|---|---|---|
| `notifications` | active notifications (without `iconPng`) | `[]` |
| `dnd` | `{on}` | `{on}` |
| `battery` | `{level, charging}` | omitted |
| `call` | `{state, number?, contactName?}` if a call is ringing/active, else omitted | omitted |
| `clipboard` | `{hash, ts}` of its last clipboard, if any | same |

After the snapshot exchange:

* The phone MAY re-send `notif.posted` (with `iconPng`) for snapshot entries to deliver
  icons; `notif.posted` is an upsert by `key`.
* **Clipboard catch-up:** if the two hashes differ, the side whose `clipboard.ts` is
  larger sends a `clipboard` message with that content (if it still has it). If the `ts` values are equal, the Mac's copy wins.

### 5.5 Echo prevention

* `clipboard` and `dnd.state` carry `origin` = `deviceId` of the device where the change happened.
* A change that arrived from the peer is never sent back to it.
* Clipboard: ignore (do not apply and do not re-send) content whose `hash` equals the last
  received or last sent hash. A local clipboard change whose hash equals the last received hash is
  not sent.
* DND: after applying a peer's `dnd.state`, the OS will report a local DND change; if it matches the
  applied value within 5 s, attribute it to the peer and do not send it.

### 5.6 `error`

`error {code, message?}`, sent right before closing. It is **plaintext** if the sender
has not derived session keys yet (`version_mismatch`, `handshake_failed`), otherwise
**encrypted**. Until a receiver has decrypted its first frame from the peer, if decryption
fails it MAY try to parse the body as a plaintext inner frame holding an `error`, only
to show the reason, and then closes anyway. Codes: `version_mismatch`, `not_paired`, `pairing_timeout`,
`pairing_rejected`, `handshake_failed`, `replaced`, `paused` (§4.11), `protocol_error`.

---

## 6. Messages

Direction: **P→M** phone to Mac, **M→P** Mac to phone, **both**. All messages also have
`type`, `id`, `ts`. `?` marks an optional field.

### 6.1 Handshake (plaintext)

| Type | Dir | Fields |
|---|---|---|
| `hello.commit` | P→M | `commit`: base64 SHA-256 of `canon(phoneHello)` |
| `hello` | both | `deviceId`, `name`, `platform`, `protocolVersion`, `identityPub`, `ephemeralPub` |
| `error` | both | `code`, `message?` (also used encrypted) |

### 6.2 Session (encrypted)

| Type | Dir | Fields |
|---|---|---|
| `pair.request` | both | `proof?`: base64, phone only, QR pairing (§4.12) |
| `pair.confirm` | both | — |
| `pair.reject` | both | `reason?` |
| `session.resume` | P→M | — (§4.11) |
| `ping` | both | — |
| `pong` | both | `refId` (id of the ping) |
| `ack` | both | `refId`, `ok`: bool, `error?`: code from §5.2 |
| `sync.snapshot` | both | `notifications`: [Notification], `dnd`: {`on`}, `battery?`: {`level`, `charging`}, `call?`: {`state`, `number?`, `contactName?`}, `clipboard?`: {`hash`, `ts`} |
| `battery` | P→M | `level`: int 0–100, `charging`: bool |

### 6.3 Clipboard

| Type | Dir | Fields |
|---|---|---|
| `clipboard` | both | `text`, `hash` (hex SHA-256 of the UTF-8 `text`), `origin` (deviceId) |

* `text` ≤ 256 KiB UTF-8; larger clipboards are not synced. Only plain text is synced.
* `ts` = when the copy happened on the origin device. The receiver records its
  "last clipboard" as (`hash`, `ts`) from the message.
* The receiver verifies `hash` against `text` and ignores the message if they differ, or if
  `origin` is its own deviceId, or if clipboard sync is turned off on that side.
* **Never sent:** content marked secret by password managers: on macOS pasteboard types
  `org.nspasteboard.ConcealedType` / `org.nspasteboard.TransientType`, on Android
  `ClipDescription.EXTRA_IS_SENSITIVE`.
* The Mac does not forward one phone's clipboard to another phone.
* Detecting changes: the Mac polls `NSPasteboard.changeCount` every 0.5 s. Android ≥ 10 lets
  only the foreground app read the clipboard, so the phone sends when (a) the accessibility
  service sees a tap on "Copy"/"Cut" and a transparent activity reads the clipboard,
  (b) the user taps the "Send clipboard" Quick Settings tile, (c) the user shares text
  to "Copy to Mac", or (d) the Xync app is in the foreground. Writing (Mac → phone) works
  in the background.

### 6.4 Notifications

**Notification** object: `key`, `packageName`, `appName`, `title`, `text`, `canReply`: bool,
`postedAt`: int64, `iconPng?`: base64 PNG (≤ 96×96 px, ≤ 24 KiB).

| Type | Dir | Fields | Notes |
|---|---|---|---|
| `notif.posted` | P→M | Notification fields | Upsert by `key` |
| `notif.removed` | P→M | `key` | |
| `notif.reply` | M→P | `key`, `text` | action; via the notification's RemoteInput |
| `notif.dismiss` | M→P | `key` | action; the phone then sends `notif.removed` |
| `notif.apps.get` | M→P | `limit` (≤ 24), `offset?` (int, default 0) | |
| `notif.apps` | P→M | `refId`, `apps`: [NotifApp], `hasMore` | |

* `key` = Android `StatusBarNotification.getKey()`. `title` ≤ 200 chars, `text` ≤ 2000 chars.
* Dismissing on the phone → `notif.removed` → the Mac removes its banner. Dismissing on the
  Mac → `notif.dismiss` → the phone cancels it (ack `ok:true` even if it was already gone, then
  `notif.removed`).
* **Which notifications the phone forwards:** clearable ones only. Skipped: ongoing and
  foreground-service notifications, group summaries, media/transport, importance MIN,
  notifications with neither title nor text, and Xync's own (except its "test" channel).
* **Text:** for conversations (MessagingStyle), `title` is the conversation or sender and
  `text` is the latest message *from someone else* ("Sender: text" in groups). So a reply
  the user just sent doesn't come back as a new notification.
* **Updates:** the phone sends `notif.posted` again for the same `key` only when `title`,
  `text` or `canReply` changed.
* **`canReply`** is true when the notification has an action with a free-form RemoteInput
  (preferring `SEMANTIC_ACTION_REPLY`). `notif.reply` fills every free-form RemoteInput of
  that action with `text` and fires it. Acks: `ok`, `not_found` (no such key),
  `unsupported` (no reply action), `permission_denied` (notification access off),
  `failed`.
* **Mac display:** a `notif.posted` with a new key or changed title/text shows a banner.
  Snapshot entries and icon-only updates are added to Notification Center *quietly*
  (passive, no banner/sound). The receiver of a snapshot removes notifications it shows
  that aren't in the snapshot. The Mac keeps a per-app mute list (by `packageName`): muted
  apps are not shown, but are still tracked.
* **App list** (so the user can turn any app off, also before it ever notifies): `notif.apps.get` is a
  request like `sms.*.get` (§6.6): not queued, 15 s timeout. **NotifApp**: `packageName`, `name`,
  `iconPng?` (same limits as a Notification's; always the app's own icon, never a contact photo).
  The phone lists apps with a launcher icon, except Xync, sorted by `name`; it needs no permission
  beyond `QUERY_ALL_PACKAGES`. Paging by `offset` (number of apps already received); 24 icons of
  24 KiB fit a frame (§3). The Mac asks when its Notifications page opens, at most once per session,
  and keeps the list in memory only.
* Android 15+ hides content of notifications that contain one-time codes from
  third-party listeners; such notifications arrive with the redacted text.

### 6.5 Files

| Type | Dir | Fields |
|---|---|---|
| `file.offer` | both | `fileId` (uuid), `name`, `size` (int64), `mime`, `pullId?`, `relPath?` (P→M, §6.11), `destDir?` (M→P, §6.11) |
| `file.accept` | both | `fileId`, `offset` (int64, 0 for a new transfer) |
| `file.reject` | both | `fileId`, `reason?` |
| `file.chunk` | both | `fileId`, `offset`, `payloadSize` + raw bytes |
| `file.done` | both | `fileId`, `sha256` (hex, whole file) |
| `file.cancel` | both | `fileId`, `reason?` (either side aborts; delete partial data) |

Transfer:

1. Sender → `file.offer`. Receiver acks, then (user or auto-accept) → `file.accept {offset:0}` or `file.reject`.
2. Sender sends `file.chunk`s of **256 KiB** (last one shorter), with at most **32 unacked chunks** (8 MiB) in
   flight. (Phones in Wi-Fi power-save mode see 100–500 ms round trips; a smaller window
   caps throughput at a few MB/s even though the link does 50 MB/s.)
3. The receiver writes a chunk only if `offset == bytesWritten`, then acks it once the bytes are
   written to disk. Otherwise it acks `ok:false, error:"bad_offset"` and drops it. A sender that gets
   `bad_offset` stops sending and re-sends `file.offer` to resync.
4. After the last chunk is acked → `file.done {sha256}`. The receiver checks the hash: ack `ok:true`
   and moves the file into place, or acks `ok:false, error:"sha256_mismatch"` and deletes it.

**Resume:** after a reconnect the sender re-sends `file.offer` (new message `id`, **same
`fileId`**) for every unfinished outgoing transfer that had been accepted (an offer that was
never acked is simply retried by the action queue). A receiver that has partial data for
that `fileId` replies `file.accept {offset: bytesWritten}` without asking the user; the
sender continues from that offset. On `file.accept`, the sender drops its in-flight state for that file and starts from `offset`.

* Both receivers **auto-accept** offers from the paired device (it is the user's own device).
* The receiver keeps partial data for 24 h (hidden `.xyncpart` file on the Mac, a pending
  MediaStore item on Android), then deletes it. The resume offset is what is really on
  disk (chunks are acked after `write`; not every chunk is fsynced, so after a crash the
  offset may be smaller than the last ack, and that is fine).
* `name` is sanitized by the receiver: path separators and control characters removed,
  leading dots stripped, at most 200 chars, empty → `file`.
* Save locations: Android `Downloads/Xync`, Mac `~/Downloads/Xync`. Name clashes → `name (1).ext`.
* Android sends from a private copy of the shared file (share-sheet read permission doesn't
  outlive the share activity), so resume works even long after sharing.

### 6.6 SMS

**SmsThread**: `threadId` (string), `addresses`: [string], `contactName?`, `snippet`, `date`
(int64), `unreadCount`: int.

**SmsMessage**: `msgId` (string), `threadId`, `address`, `contactName?`, `body`, `date`, `box`:
`inbox|sent|outbox|failed|queued|draft`, `read`: bool.

| Type | Dir | Fields |
|---|---|---|
| `sms.threads.get` | M→P | `limit` (≤ 100), `before?` (date, for paging) |
| `sms.threads` | P→M | `refId`, `threads`: [SmsThread], `hasMore` |
| `sms.messages.get` | M→P | `threadId`, `limit` (≤ 100), `before?` |
| `sms.messages` | P→M | `refId`, `threadId`, `messages`: [SmsMessage], `hasMore` |
| `sms.received` | P→M | `message`: SmsMessage |
| `sms.send` | M→P | `address`, `body` (action; ack after the platform reports the send result) |
| `sms.read` | M→P | `threadId`, `upTo` (date) (action) |

* `*.get` are requests, not actions: they are not queued. No response within 15 s → show an error.
* Order: `threads` newest first (by `date` of the latest message); `messages` newest first.
  `before` = only items strictly older than this date (paging: pass the oldest date you have).
* Threads are built from SMS only. `addresses` holds the thread's address(es), `snippet` the
  latest message, `unreadCount` the unread incoming messages.
* `sms.received` is sent for each new **incoming** SMS. The phone watches the SMS provider
  (`content://sms`), not the SMS_RECEIVED broadcast, so `msgId`/`threadId` are the stored ids.
  The Mac doesn't post its own notification for it, because the phone's messaging app
  notification already arrives through §6.4.
* `sms.send` is acked **after** the radio reports the result (deferred ack, §5.2):
  `ok`, or `failed` (no service, rejected…), or `permission_denied`. Android stores sent
  messages in the provider itself, so the Mac re-fetches the thread to see them.
* `sms.read`: the user read this conversation on the Mac, so the phone marks its incoming messages
  dated `upTo` or earlier as read. The Mac sends it only while the conversation is open in the active
  window. Android lets only the default messaging app change the SMS store, so the phone (1) tries the
  store, then (2) if messages are still unread, triggers the "Mark as read" action of that conversation's
  notification (needs notification access; skipped if a message newer than `upTo` is unread). A
  notification without that action is just cleared. Ack after checking the store: `ok`,
  `permission_denied` (no SMS access) or `unsupported` (still unread on the phone). Whatever the
  answer, the Mac keeps showing the conversation as read up to `upTo` while it runs.
* Not supported: RCS (apps cannot access it; it shows up through notifications instead) and MMS.

### 6.7 Calls

| Type | Dir | Fields |
|---|---|---|
| `call.state` | P→M | `state`: `ringing|active|ended`, `number?`, `contactName?`, `muted?` (bool) |
| `call.action` | M→P | `action`: `answer|decline|end|mute|unmute` (action) |
| `call.dial` | M→P | `number` (action) |
| `calls.log.get` | M→P | `limit` (≤ 100), `before?` (date, for paging) |
| `calls.log` | P→M | `refId`, `calls`: [CallLogEntry], `hasMore` |
| `calls.read` | M→P | `upTo` (date) (action) |

* `call.state` is sent on every change: `ringing` (incoming, with the caller), `active`
  (answered or dialing out), `ended` (back to idle, once). `number` is omitted when hidden;
  for outgoing calls it is the number from `call.dial` if the Mac started the call.
  `contactName` comes from the phone's contacts.
* `call.action`: `answer` / `decline` act on the ringing call, `end` / `mute` / `unmute` on the
  active one. Ack errors: `not_found` (no such call), `permission_denied`, `failed`.
  Android uses `TelecomManager.acceptRingingCall()` / `endCall()`.
* **Mute** (the phone's microphone, so the other side stops hearing the user): Android uses
  `AudioManager.setMicrophoneMute()` (permission `MODIFY_AUDIO_SETTINGS`, granted at install), the same
  switch its own call screen uses. `muted` in `call.state` (and in the snapshot's `call`) is the
  microphone's state while `active`: the phone sends a new `call.state` whenever it changes, whoever
  changed it (the Mac, or the user on the phone, seen through `ACTION_MICROPHONE_MUTE_CHANGED`). Omitted
  = not muted (and always omitted while `ringing`). When the call ends, a phone that muted the
  microphone for the Mac unmutes it again, so the next call (or a voice note) isn't silent.
* `call.dial` uses `TelecomManager.placeCall()`, which works from the background (no screen
  is opened on the phone).
* **CallLogEntry** (recent calls): `callId` (string), `number?` (omitted when hidden), `contactName?`,
  `date` (int64, when the call started), `durationSec` (int, 0 if not answered), `kind`:
  `incoming|outgoing|missed|rejected|blocked|voicemail`.
* `calls.log.get` is a request like `sms.*.get` (§6.6): not queued, 15 s timeout, newest first,
  `before` = only entries strictly older than this date. The phone reads `CallLog.Calls` (needs
  `READ_CALL_LOG`; without it the answer is an empty list). After a `call.state` `ended` the Mac MAY
  fetch the log again to show the new entry.
* `calls.read`: the user saw the recent calls on the Mac, so the phone marks missed calls dated `upTo` or
  earlier as seen (`CallLog.Calls` `NEW` / `IS_READ`, needs `WRITE_CALL_LOG`) and clears the phone app's
  missed-call notification, unless a newer missed call is still unseen. Ack errors:
  `permission_denied`, `failed`.
* Not supported: call audio on the Mac (Android and macOS block it). Audio stays on the
  phone or its Bluetooth earbuds; both apps say so once in their call UI.

### 6.8 Do Not Disturb

> **Not implemented in the apps for now** (removed on the user's request after M7). The
> messages stay reserved in the protocol (schema, fixtures and models are kept, so both apps
> still decode them); a received `dnd.set` gets ack `unsupported`, `dnd.state` is ignored.
> The design that was built and tested is in git history (commit `72e7e6f`).

| Type | Dir | Fields |
|---|---|---|
| `dnd.state` | both | `on`: bool, `origin` (deviceId where the change happened) |
| `dnd.set` | both | `on`: bool (action: "set **your** DND to this") |

* `dnd.state` is sent when the local DND changes (unless it was caused by the peer, §5.5).
  If sync is on, the receiver applies it locally.
* Android "on" = interruption filter `PRIORITY`; "off" = `ALL`.

### 6.9 Screen mirroring & input

| Type | Dir | Fields |
|---|---|---|
| `mirror.start` | M→P | `maxHeight?` (default 1080), `fps?` (default 30) (action; ack once capture runs, or `ok:false, error:"rejected"` if the user declines) |
| `mirror.stop` | both | `reason?` |
| `mirror.config` | P→M | `width`, `height` (encoded size; sent before the first frame and after every change, e.g. rotation), `canControl?` (false = the phone can't inject input because its accessibility service is off; omitted = true) |
| `mirror.frame` | P→M | `keyframe`: bool, `ptsUs`: int64, `payloadSize` + H.264 bytes |
| `mirror.keyframe` | M→P | — (requests an IDR frame, e.g. after a decode error) |
| `input.tap` | M→P | `x`, `y` |
| `input.swipe` | M→P | `x1`, `y1`, `x2`, `y2`, `durationMs` |
| `input.key` | M→P | `key`: `back|home|recents` |
| `input.touch` | M→P | `action`: `down|move|up`, `x`, `y` (one finger, live) |

* **Start:** the phone must ask the user (Android shows its screen-capture consent every
  session). It acks `mirror.start` once frames flow, `ok:false, error:"rejected"` if the user
  declines, `busy` if it is already mirroring (the Mac then sends `mirror.stop` and tries once more:
  it may be a session from before a reconnect). Android 14+: capture runs in a foreground
  service of type `mediaProjection`. If the consent screen can't be opened from the
  background, the phone shows a notification "Tap to mirror".
  With the optional one-time grant `adb shell appops set com.theadidev.xync PROJECT_MEDIA allow`
  Android answers the consent request itself. Starting with no tap on the phone also needs the
  `WRITE_SECURE_SETTINGS` grant below: Android blocks background activity starts unless Xync's
  accessibility service is on.
* **Size:** the shorter side ≤ `maxHeight` (default 1080) and the longer side ≤ 1920, aspect
  kept, both multiples of 16. Portrait 1080×2340 → 880×1920.
* **Rate:** up to `fps` (default 30); a still screen produces few frames. Keyframe every 2 s
  and on `mirror.keyframe`.
* **Adaptive bitrate:** starts at 6 Mbit/s (1–12). When encoded frames pile up unsent (more
  than 3), the phone drops frames until the next keyframe, asks the encoder for one and
  lowers the bitrate by 25%; after 5 s without backlog it raises it by 10%.
* The phone sends `mirror.stop` when capture ends on its side (user tapped "Stop sharing",
  screen locked…). The Mac sends `mirror.stop` when its window closes, and also at the start of a
  session or when frames arrive while it isn't mirroring, so a phone never keeps sharing unwatched.
* Each `mirror.frame` payload is one access unit in **Annex-B** format. Every keyframe is
  preceded by SPS and PPS NAL units **in the same payload**.
* An access unit too big for one frame is dropped; the phone lowers the bitrate and sends a keyframe.
* **Live touch (preferred):** the Mac sends `input.touch` `down` when the mouse button goes
  down, `move` at most every 16 ms while dragging, `up` on release, so the phone's finger moves
  *while* the user drags. A scroll-wheel gesture is sent the same way (down at the pointer, moves
  by the scroll distance, up when scrolling stops). Android replays it as one continued
  accessibility gesture (`StrokeDescription.continueStroke`). If a `move`/`up` arrives without a
  `down`, the phone starts a new touch there. `input.tap`/`input.swipe` stay valid for one-shot
  gestures.
* **Payment apps:** UPI/banking apps refuse to run while a non-Play-Store accessibility service
  is on. By default the phone switches its service on only while mirroring (when mirroring
  starts, before asking for consent) and off when it ends. That needs the one-time grant
  `adb shell pm grant com.theadidev.xync android.permission.WRITE_SECURE_SETTINGS`; without it
  the user turns the service on/off by hand. The user can also choose "always on" (needed for
  copy detection, §6.3) or "off".
* **Low latency:** the encoder runs in real-time mode without B-frames; the phone holds a
  low-latency Wi-Fi lock while mirroring (power saving adds 100–500 ms); the Mac asks for
  60 fps by default and the phone's adaptive bitrate keeps it within the network.
* Input coordinates are normalized 0–1 relative to the last `mirror.config` (x right, y down),
  i.e. to the screen in its current orientation. Android injects them with
  `AccessibilityService.dispatchGesture` (tap = 50 ms stroke) and `performGlobalAction`.
  A long press = `input.swipe` with the same start and end and `durationMs` ≥ 500.
* The sender SHOULD send control messages before queued `mirror.frame`s, so video never delays acks or input.

### 6.10 Contacts

**Contact**: `contactId` (string), `name`, `numbers`: [ContactNumber] (at least one), `starred`: bool,
`hasPhoto?`: bool (omitted = no photo).
**ContactNumber**: `number`, `label?` (the phone's label for it, e.g. "Mobile", "Work").

| Type | Dir | Fields |
|---|---|---|
| `contacts.get` | M→P | `limit` (≤ 500), `offset?` (int, default 0) |
| `contacts` | P→M | `refId`, `contacts`: [Contact], `hasMore` |
| `contacts.photos.get` | M→P | `contactIds`: [string], `size`: `small|large` |
| `contacts.photos` | P→M | `refId`, `size`, `photos`: [ContactPhoto] |

* A request like `sms.*.get` (§6.6): not queued, 15 s timeout.
* Only contacts with at least one phone number, sorted by `name` the way the phone sorts them.
  Paging by `offset` (number of contacts already received). The Mac fetches all pages when its
  Contacts page opens and keeps them in memory only; it never stores them on disk.
* Numbers are de-duplicated per contact (same digits = one entry). Without `READ_CONTACTS` the
  answer is an empty list.
* **Photos** are fetched separately, only for contacts with `hasPhoto` that the Mac is showing:
  `contacts.photos.get` (a request like the others, 15 s timeout) with at most **30** ids for
  `small` and **5** for `large`. **ContactPhoto**: `contactId`, `jpeg` (base64). The phone
  center-crops each photo to a square and sends a JPEG of at most **96 px** (`small`, for lists) or
  **360 px** (`large`, for a contact's card); a contact without a photo is left out of `photos`.
  Android: `Contacts.openContactPhotoInputStream` (thumbnail for small, the high-res photo for large).
  The Mac keeps photos in memory only and asks again after a refresh.
* Not included: emails, addresses. Read-only: the Mac cannot edit contacts.

### 6.11 Phone files (browse & pull)

The Mac can browse the phone's storage (internal storage, SD cards, USB drives) and copy files
and folders either way.

**Paths** are `/`-separated, without a leading `/`. The first segment is a **volume id**:
`primary` for internal shared storage (Android `/storage/emulated/0`), the volume's UUID for others
(an SD card or USB drive, e.g. `1A2B-3C4D`). `""` is the top level, whose entries are the volumes.
A path with an empty, `.` or `..` segment, or an unknown volume, is answered with `not_found`.

**FsEntry**: `name`, `dir`: bool, `size` (int64, 0 for folders), `modified` (int64, ms),
`volume?`: FsVolume (only on the top-level entries, where `name` is the volume id and `dir` is true).

**FsVolume**: `label` (the phone's name for it, e.g. "Internal storage", "SanDisk SD card"),
`kind`: `internal|sdcard|usb|other`, `total`, `free` (int64 bytes), `writable`: bool.

| Type | Dir | Fields |
|---|---|---|
| `fs.list` | M→P | `path` |
| `fs.listing` | P→M | `refId`, `path`, `entries`: [FsEntry], `error?`: `permission_denied|not_found|failed` |
| `fs.pull` | M→P | `path` (a file or a folder) |
| `fs.pulling` | P→M | `refId`, `files` (int), `bytes` (int64), `error?`: `permission_denied|not_found|failed` |
| `fs.mkdir` | M→P | `path` (the new folder; its parent must exist) |
| `fs.copy` | M→P | `paths`: [string], `destDir`, `move`: bool |
| `fs.delete` | M→P | `paths`: [string] |
| `fs.changed` | P→M | `refId`, `error?`: `permission_denied|not_found|exists|no_space|failed` |

* `fs.list` and `fs.pull` are requests like `sms.*.get` (§6.6): not queued, 15 s timeout.
  `entries` are in no particular order; symbolic links are not listed. Hidden entries (name starting
  with `.`) are included; the Mac hides them.
* `fs.list ""` lists the **mounted** volumes (internal first). It needs no permission. Volumes come
  and go (card removed, USB drive plugged in), so the Mac lists the top level again whenever it shows it.
  Android: `StorageManager.getStorageVolumes()`; `kind` is `usb` when the system calls it a USB
  drive, else `sdcard` for removable volumes.
* Below the top level, needs Android's **All files access** (`MANAGE_EXTERNAL_STORAGE`), which the
  user switches on in the phone's settings; it covers every volume. Without it:
  `error: permission_denied` and no entries.
* **Pull (phone → Mac):** the phone answers `fs.pulling` with the number of files and bytes, then
  sends each regular file under `path` (recursively; a single file for a file path) as a normal
  transfer (§6.5) whose `file.offer` carries `pullId` = the `fs.pull` id and `relPath` = the file's
  path relative to the parent of `path` (pulling `primary/DCIM/Camera` gives `Camera/a.jpg`,
  `Camera/2024/b.jpg`; pulling `primary/Download/x.pdf` gives `x.pdf`). Empty folders are not sent.
  `path` must be inside a volume (at least 2 segments): a whole volume can't be pulled.
  The Mac saves a pulled file under the destination it chose for that pull, sanitizing each
  `relPath` segment like `name`; an offer with an unknown `pullId` is saved like any other file.
  Pulled files send no "sent" notification on the phone.
* **Push (Mac → phone):** a `file.offer` with `destDir` (a path as above, at least the volume id) is
  saved in that folder, which the phone creates if needed, instead of `Downloads/Xync`. Name
  clashes → `name (1).ext`. Without All files access, or on a volume that isn't writable, the offer
  is acked `permission_denied`; an unknown volume → `not_found`. The Mac sends a dropped folder
  as one offer per file, with `destDir` = target folder + the file's sub-folder.
* **Changing files on the phone:** `fs.mkdir`, `fs.copy` (copy, or move with `move: true`) and `fs.delete`
  are requests that are **never queued or re-sent**: a delete must not happen later, after the user
  moved on. The phone answers one `fs.changed` when the work is finished (no `error` = all of it was done).
  * `fs.mkdir` times out after 15 s. Copying and deleting can take long, so the Mac waits up to 10 min
    and gives up when a new session starts; it lists the folder again after every answer, good or bad.
    The phone works on them one at a time, apart from `fs.list`, so browsing goes on meanwhile.
  * Every path in `paths` must be inside a volume (at least 2 segments): a volume itself can't be moved,
    copied or deleted. `destDir` is a folder that exists (at least the volume id). A volume that isn't
    writable → `permission_denied`.
  * All `paths` are checked before anything is changed. After that, the first failure stops the rest; items
    already done stay done, and a half-copied item is removed.
  * Nothing is ever overwritten: name clashes → `name (1).ext` (`fs.mkdir` → `exists`). Moving an item
    to the folder it is already in does nothing. A folder can't go into itself (`failed`).
  * A move between volumes is a copy followed by a delete of the original, only once the whole copy succeeded.
  * `fs.delete` is **permanent** (Android has no trash for files), so the Mac asks first. Symbolic links
    are never followed.
* Not supported (for now): rename.

### 6.12 Photos & videos

The Mac shows the phone's photo library (camera, screenshots, downloaded and messaging-app images,
videos) as a grid, newest first, and copies originals to the Mac. Unlike §6.11 this goes through the
phone's media index, not folders, so it needs no All files access.

**MediaItem**: `mediaId` (string, opaque to the Mac, stable while the item exists), `name` (file name),
`mime`, `video`: bool, `size` (int64 bytes), `taken` (int64 ms: when it was taken, else when the file
was last modified), `width`, `height` (int px, 0 = unknown), `albumId` (string), `durationMs?` (int64, videos).

**MediaAlbum**: `albumId`, `name` (the phone's name for it, e.g. "Camera", "Screenshots", "WhatsApp Images"),
`count` (int), `coverId` (`mediaId` of its newest item).

**MediaThumb**: `mediaId`, `length` (int, bytes of its JPEG in the payload).

| Type | Dir | Fields |
|---|---|---|
| `media.get` | M→P | `limit` (≤ 500), `offset?` (int, default 0), `albumId?`, `kind?`: `image|video` |
| `media` | P→M | `refId`, `items`: [MediaItem], `hasMore`, `total` (int), `limited?`: bool, `error?`: `permission_denied|failed` |
| `media.albums.get` | M→P | — |
| `media.albums` | P→M | `refId`, `albums`: [MediaAlbum], `error?`: `permission_denied|failed` |
| `media.thumbs.get` | M→P | `mediaIds`: [string], `size`: `grid|large` |
| `media.thumbs` | P→M | `refId`, `size`, `thumbs`: [MediaThumb], `missing?`: [string], `payloadSize` + JPEG bytes |
| `media.pull` | M→P | `mediaIds`: [string] (≤ 500) |
| `media.pulling` | P→M | `refId`, `files` (int), `bytes` (int64), `error?`: `permission_denied|not_found|failed` |
| `media.changed` | P→M | — |

* The `*.get` and `media.pull` messages are requests like `sms.*.get` (§6.6): not queued, 15 s timeout.
* **Order and paging:** items are sorted by `taken`, newest first (ties: newer item first).
  `offset` = number of items already received for the same `albumId` + `kind`; `total` = how many
  items match. The phone keeps the sorted list between requests, so offsets stay stable until it
  sends `media.changed`. The Mac de-duplicates by `mediaId` anyway. No `albumId` = every album;
  no `kind` = photos and videos.
* **Albums** are listed largest first. The Mac keeps items and albums in memory only.
* **Permission:** Android's Photos and videos permission (`READ_MEDIA_IMAGES` + `READ_MEDIA_VIDEO`,
  `READ_EXTERNAL_STORAGE` before Android 13) or All files access. Without either:
  `error: permission_denied` and nothing listed. When the user allowed only some photos
  (Android 14+), answers contain only those and `media` carries `limited: true`.
* **Thumbnails:** at most **24** ids for `grid` and **2** for `large`. `grid` = a JPEG whose shorter
  side is at most **256 px** (not cropped: the Mac crops for its square tiles); `large` = longest side
  at most **1600 px**, for the big view. Videos give a frame. The JPEGs follow the JSON as one payload,
  in `thumbs` order (`length`s add up to `payloadSize`). The whole payload stays under **960 KiB**: the
  phone re-encodes a thumbnail that doesn't fit at a lower quality or size; one that still doesn't
  fit is left out of both `thumbs` and `missing`, and the Mac may ask again. `missing` = ids that are
  gone or have no picture; the Mac doesn't ask for those again until the next `media.changed`.
  Android: `ContentResolver.loadThumbnail`.
* **Pull (phone → Mac):** like `fs.pull` (§6.11). The phone answers `media.pulling` with the number of
  files and bytes it will send (unknown ids are skipped; `not_found` only if none is left), then sends
  each original as a normal transfer (§6.5) whose `file.offer` carries `pullId` = the `media.pull` id
  and `relPath` = the item's `name`. The Mac saves them into the folder it chose for that pull
  (name clashes → `name (1).ext`). Originals are sent unchanged, location data included where
  Android allows it (`ACCESS_MEDIA_LOCATION`). No "sent" notification on the phone.
* **`media.changed`**: the library changed (photo taken, screenshot, download, delete). Sent at most
  once every 2 s while connected, not queued. The Mac reloads what it shows if it wants to.
* Not supported (for now): delete, edit, favourites, copying into the phone's gallery.

### 6.13 Wallpapers

The Mac draws the phone on its Home page as a phone frame filled with the phone's own home-screen
wallpaper.

| Type | Dir | Fields |
|---|---|---|
| `wallpaper.get` | M→P | — |
| `wallpaper.changed` | P→M | — |
| `wallpaper` | P→M | `refId`, `screenWidth`, `screenHeight` (int px), `width?`, `height?` (int px of the JPEG), `error?`: `permission_denied|unavailable|failed`, `payloadSize` + JPEG bytes |

* A request like `sms.*.get` (§6.6): not queued, 15 s timeout. The Mac asks once per connection and
  after every `wallpaper.changed`, and keeps the picture in memory only.
* **`wallpaper.changed`**: the home-screen wallpaper changed. Sent about 2 s after the last change while
  connected, not queued. It may come without a real change; the Mac just asks again.
* `screenWidth` × `screenHeight` = the phone's full display in portrait (shorter side first), always
  sent, so the Mac can give the frame the phone's proportions even without a picture.
* The picture: the home-screen wallpaper as one JPEG after the JSON, scaled (never cropped or
  enlarged) so its longer side is at most **800 px**, and at most **300 KiB** (the phone lowers the
  quality until it fits). `width`/`height` describe that JPEG. The Mac crops it to the screen's shape,
  the way the launcher shows it.
* Errors (then `payloadSize` is 0 and there are no `width`/`height`): `permission_denied` = Android
  doesn't let Xync read the wallpaper (from Android 13 that needs All files access; before, Storage);
  `unavailable` = no still picture (e.g. a live wallpaper without a preview); `failed` = anything else.
  The Mac then draws the frame with a plain gradient.
* Android: the home wallpaper's file first (`getWallpaperFile(FLAG_SYSTEM)`; Samsung's layered
  wallpapers report as live wallpapers but keep this file), then `getDrawable()`, and a live wallpaper's
  preview thumbnail only as a last resort. Changes: `OnColorsChangedListener` for the home screen, plus
  the `ACTION_WALLPAPER_CHANGED` broadcast. Not supported: the lock-screen wallpaper.

The other way round, the phone fills the screen of the MacBook it draws with the Mac's own desktop picture:

| Type | Dir | Fields |
|---|---|---|
| `wallpaper.mac` | M→P | `width?`, `height?` (int px of the JPEG), `payloadSize` + JPEG bytes |

* The Mac sends it at the start of every session (after the phone's `sync.snapshot`) and again when the
  desktop picture changes. Plain message: no ack, not queued. The phone keeps it in memory only.
* The picture: the desktop picture of the built-in display (else the main one), scaled and limited like the
  phone's above (800 px, 300 KiB, never cropped or enlarged). The phone crops it to the screen it draws.
* `payloadSize` 0 (then no `width`/`height`) = the Mac has no picture it can read; the phone then shows its
  own drawn wallpaper. A phone that never gets this message (older Mac app) does the same.
* macOS reports still pictures only; a moving wallpaper may come as a still or not at all.

---

## 7. Test assets

| Path | Content |
|---|---|
| `protocol/schema.json` | Machine-readable list of every message: direction, fields, ack/queue/TTL |
| `protocol/fixtures/<type>.json` | One sample per message type (`<type>.<variant>.json` for extra variants). Read the type from the JSON's `type` field, not the file name. |
| `protocol/vectors/canonical.json` | `canon()` inputs → exact output strings |
| `protocol/vectors/handshake.json` | Fixed keys + hellos → commit, transcript, ikm, session keys, pairing code |
| `protocol/vectors/frames.json` | Session keys + counters + inner frames → exact wire bytes |

Every app's unit tests MUST:

1. decode every fixture into its typed model, re-encode it and compare it with the original
   **as a JSON tree** (key order does not matter; numbers compare by value);
2. reproduce every vector byte-for-byte (canonical strings, commit, transcript, keys, code,
   encrypted frames) and decrypt every frame in `frames.json`.

Implementation notes for typed models:

* Kotlin (`kotlinx.serialization`): `Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }`.
* Swift (`Codable`): optional properties are omitted automatically (`encodeIfPresent`); never
  encode `nil` as `null`.
* Fixture float values are exactly representable in binary (0.25, 0.5…) so re-encoding compares equal.
