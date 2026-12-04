# Xync for Android

The Android app of Xync: your Android phone on your Mac. It sends notifications, messages, calls,
photos and files to the Mac, and lets the Mac mirror and control the screen, over your local Wi-Fi
with end-to-end encryption.

The Mac app lives in **[xync-mac](https://github.com/adipanchal/xync-mac)**. Both apps speak the
same wire protocol, described in [`protocol/`](protocol/).

| Folder | What |
|---|---|
| `app/` | Kotlin + Jetpack Compose app |
| `protocol/` | **The contract.** `PROTOCOL.md` (source of truth), `schema.json`, `fixtures/`, `vectors/` |
| `tools/` | Python reference implementation, `fakepeer.py`, vector generator, consistency checks |

## Build & run

Android Studio 2026.2+: open this folder and press Run. From the command line:

```sh
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
./gradlew installDebug          # phone connected over USB with USB debugging on
```

**Tests**: `scripts/test.sh` (protocol checks, Python reference, Android JVM unit tests).

**Logs**: `adb logcat -s XyncConn XyncDiscovery`.

## Changing the protocol

`protocol/` and `tools/` exist in both repos. **The master copy is in
[xync-mac](https://github.com/adipanchal/xync-mac)**: change them there, run
`xync-mac/scripts/sync-shared.sh` to copy them here, then update both apps and commit both repos.
`scripts/check-shared.sh` (part of the tests) fails if the two copies differ.

## Testing without a Mac

See [tools/README.md](tools/README.md): `fakepeer.py --as mac` stands in for the Mac app.

## Working on both apps

Keep both repos side by side:

```
xync/
├── xync-mac/        https://github.com/adipanchal/xync-mac
└── xync-android/    https://github.com/adipanchal/xync-android
```
