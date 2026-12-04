# tools/

| File | Purpose |
|---|---|
| `xyncproto.py` | Python reference implementation of `protocol/PROTOCOL.md` (canonical hello, keys, AEAD, framing, schema validation) |
| `fakepeer.py` | Full peer that stands in for the Mac or the phone, with an interactive prompt |
| `gen_vectors.py` | Writes `protocol/vectors/*.json` from fixed keys; `--check` verifies they are current |
| `check_protocol.py` | PROTOCOL.md ↔ schema.json ↔ fixtures ↔ vectors consistency |
| `test_protocol.py` | RFC test vectors, vector re-verification, fixture round-trip, end-to-end fakepeer↔fakepeer |
| `run_tests.sh` | Runs all of the above (creates `.venv` on first run) |

## Setup

```sh
cd tools
python3 -m venv .venv && .venv/bin/pip install -r requirements.txt
./run_tests.sh
```

## fakepeer

```sh
# Pretend to be the Mac, so the Android app can connect to it
tools/.venv/bin/python tools/fakepeer.py --as mac --pair

# Pretend to be the phone, connecting to the real Mac app (found via beacon/Bonjour)
tools/.venv/bin/python tools/fakepeer.py --as phone --pair
tools/.venv/bin/python tools/fakepeer.py --as phone --connect 192.168.1.20:52100   # manual address
```

It prints every message (`->` sent, `<-` received). Type at the prompt:

```
list                              all fixtures
send notif.posted title="Hello"   send a fixture (fresh id/ts, overrides parsed as JSON when possible)
send clipboard text="from fakepeer"   (hash and origin are filled in for you)
send call.state state=ringing
raw {"type":"battery","level":12,"charging":false}
confirm / reject                  answer the pairing code
drop                              kill the connection (the phone side reconnects with backoff)
resend <id-prefix>                re-send an unacked action with the same id (tests dedupe)
pause / unpause                   (mac) disconnect the phone without unpairing (§4.11)
resume                            (phone) reconnect as if the user had asked (§4.11)
status | pair | forget | quit
```

Useful flags: `--auto-confirm`, `--ack fail|none` (test failure UI / retry and TTL), `--protocol-version 2`
(test "Update the other app"), `--ephemeral` (fresh identity), `--show-ping`, `--full`.
As the phone, it answers `sms.threads.get`, `sms.messages.get`, `calls.log.get`, `contacts.get`, `contacts.photos.get`, `notif.apps.get`, `fs.list`, `media.*`, `wallpaper.get` and `mirror.start` with fixtures (`--fs-root DIR` serves `fs.list` / `fs.pull` from a real folder as the `primary` volume; `--fs-volume ID=DIR` adds an SD card; `--media-dir DIR` serves `media.*` from a folder, sub-folders = albums; `--wallpaper FILE.jpg` answers `wallpaper.get`, else `permission_denied`).
As the Mac, `--wallpaper FILE.jpg` sends that picture as `wallpaper.mac`.
State (identity, pairing, last address) is kept in `~/.xync-fakepeer/<role>/state.json`.
As the Mac, `--pair` keeps pairing mode on until a phone pairs. The real app turns it off after 120 s.

### Troubleshooting on the Mac

* **macOS firewall**: the first time `fakepeer --as mac` listens, allow incoming connections for
  Python (System Settings → Network → Firewall → Options). Otherwise the phone can't connect.
* **VPN split tunneling / transparent proxies** (for example Proton VPN "Split Tunneling") can
  capture local-network traffic from Python, so connections to the Mac's own LAN IP or UDP
  broadcasts silently go nowhere. Pause the VPN while testing, or use `--connect 127.0.0.1:52100`
  when both fakepeers run on the same Mac.
