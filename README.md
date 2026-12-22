# ClipSync

Copy something on your Mac, paste it on your Android phone. Copy something on
the phone, paste it on the Mac. Text and screenshots, both directions, and it
works when the two devices are on different networks.

No account. No sign-in. No server that can read what you copy: the relay only
ever holds ciphertext, and the key never leaves your two devices.

## What it does

- **Text and images.** Anything you copy as text, and any screenshot or picture
  copied as an image, up to 1 MB.
- **Works anywhere.** The two devices do not need to be on the same Wi-Fi. They
  talk through a small relay that cannot decrypt anything.
- **No setup to understand.** The Mac shows an eight-character code, you type
  it on the phone once, and that is the whole pairing.
- **Ten entries of history** on each side, with the newest first. Delete an
  entry on the phone with the small x next to it.

## What it does not do

- No file transfer. Text and images only, 1 MB per clip. Anything larger is
  refused with a message rather than silently dropped.
- No accounts, no sync of anything else, no telemetry, no analytics.
- The relay keeps at most ten clips per room for 24 hours, in memory, and
  writes nothing to disk.

## How it works

Two devices share one random 32-byte key. Every clip is sealed with
ChaCha20-Poly1305 under a key derived from that key, with the room id as
associated data, and posted to a relay. The relay stores the room id and the
ciphertext, hands clips to whoever asks for that room, and cannot read them.

Pairing hands the key over without either device being on the same network:
the Mac invents the key and a short code, posts the key sealed under a key
derived from the code, and the phone claims it. The short code is never the
secret and never crosses the network in a form that reveals the key.

`docs/HOW-IT-WORKS.md` has the wire format and the reasoning.

## Install

You need a Mac on macOS 12 or newer with Python 3, an Android phone on Android
9 or newer, and somewhere to run the relay (or the public one).

### Mac

```sh
cd mac
sh install.sh
```

That copies the daemon to `~/Library/Application Support/ClipSync`, creates its
self-signed certificate, installs a launchd agent so it starts at login and
restarts if it dies, and prints the first pairing code.

### Android

Build the app and install it:

```sh
cd android
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Then, on the phone, two permissions the app cannot grant itself:

1. **Copy watching**: Settings, Accessibility, "ClipSync copy watcher", on.
   Without it the app cannot see a copy made in another app.
2. **Display over other apps**: allow it when the app asks. It is used for a
   fraction of a second to read the clipboard after a copy.

Android switches an accessibility service off whenever the app is updated, so
after updating the app, turn it on again.

### Relay

If you run your own, see `relay/README.md`. It is one Python file with no
dependencies, and it needs to be reachable over HTTPS at a hostname you own.

## Pairing

1. On the Mac: `python3 "$HOME/Library/Application Support/ClipSync/clipsync.py" --pair`
   prints an eight-character code and waits.
2. On the phone: open ClipSync, type the code, press Connect.
3. Both sides say paired. Copy something.

## Limits, plainly

| | |
|---|---|
| Largest clip | 1 MB (a screenshot is usually well under) |
| History | 10 entries per device, 10 per room on the relay |
| Relay retention | 24 hours, memory only, nothing on disk |
| Transports | One relay over HTTPS; no LAN, no Bluetooth |

## Privacy

What the relay can see: a room id (a hash of the key), the size of each sealed
clip, and when it was posted. What it cannot see: the content, the key, or who
you are. There is no account to tie a room to a person.

## Licence

MIT. See `LICENSE`.
