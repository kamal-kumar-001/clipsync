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

The two devices do not talk to each other. Each one talks to a relay over
HTTPS, and the relay passes sealed clips between them. You can use the public
one this project runs, or run your own. The section
[How the connection works](#how-the-connection-works) walks through both, with
the commands.

## Pairing, in short

1. On the Mac: `python3 "$HOME/Library/Application Support/ClipSync/clipsync.py" --pair`
   prints eight characters and waits.
2. On the phone: open ClipSync, type them, press Pair with Mac.
3. The screen says Connected. Copy something on either device.

## How the connection works

Your Mac and your phone never connect to each other directly. Both open an
outgoing HTTPS connection to a relay, and the relay hands sealed clips from one
to the other. That is what makes it work on mobile data, behind a home router,
or with the two devices on different networks.

The relay is one Python file with no dependencies. It keeps, per room, the last
ten sealed clips for twenty-four hours, in memory, and it cannot read any of
them: the room is a hash of a key it never sees. Running one is therefore a
small job, and you have two ways to do it.

### Option 1: use the public relay

The default is `https://clip.dmpilot.org`, the relay this project runs. Nothing
to set up: `mac/install.sh` points the Mac at it, and the phone uses it unless
you change it under Advanced. It is a small server with no promises, and it is
fine for trying the app.

### Option 2: run your own

You need a machine that can run Python 3.9 or newer, a domain name, and a way
to put HTTPS in front of a local port. The relay itself needs no account and no
credentials; only the HTTPS part does.

**1. Run the relay on the machine that will host it.**

```sh
mkdir -p ~/clipsync-relay && cd ~/clipsync-relay
curl -O https://raw.githubusercontent.com/kamal-kumar-001/clipsync/main/relay/relay.py
python3 relay.py 127.0.0.1 8090
```

It listens on localhost only, which is what you want: the proxy in front of it
is the only thing exposed.

**2. Put HTTPS in front of it.**

With a Cloudflare Tunnel, which needs a free Cloudflare account and a domain on
Cloudflare, and no inbound ports on your machine:

```sh
cloudflared tunnel login
cloudflared tunnel create clipsync
cloudflared tunnel route dns clipsync clip.example.com
```

Then `~/.cloudflared/config.yml`:

```yaml
tunnel: clipsync
credentials-file: /home/you/.cloudflared/<tunnel-id>.json
ingress:
  - hostname: clip.example.com
    service: http://127.0.0.1:8090
  - service: http_status:404
```

and start it with `cloudflared tunnel run clipsync`, or install it as a service
with `sudo cloudflared service install`.

Any other reverse proxy works just as well, if you would rather not use
Cloudflare. Caddy, for example, gets a certificate for you:

```sh
caddy reverse-proxy --from clip.example.com --to 127.0.0.1:8090
```

**3. Keep it running.** On a machine with systemd, the unit in
`relay/README.md` starts the relay at boot and restarts it if it dies:

```sh
systemctl --user enable --now clipsync-relay
loginctl enable-linger "$USER"
```

**4. Point your devices at it.**

On the Mac:

```sh
python3 "$HOME/Library/Application Support/ClipSync/clipsync.py" \
  --set-relay https://clip.example.com
```

On the phone: open ClipSync, Advanced, Relay, and type the same address. It is
saved, and the screen goes back to the one status line.

### Pairing, once

On the Mac:

```sh
python3 "$HOME/Library/Application Support/ClipSync/clipsync.py" --pair
```

It prints eight characters and waits. Type them on the phone and press Pair
with Mac. That is the only pairing you ever do: the Mac invents a 32-byte key,
seals it under a key derived from those eight characters, and the phone claims
it. The characters are never the key and are single-use.

### If you would rather not use a relay at all

Then this version is not for you yet, and it is better to say so than to
promise something the code does not do. The Mac daemon can serve a direct
encrypted connection on your local network, and the daemon side of that is
built, but the phone's pairing screen only pairs through a relay, so on a fresh
install a relay is required.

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
