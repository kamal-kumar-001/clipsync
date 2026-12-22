# The relay

One Python file, standard library only. It holds ciphertext, hands it out, and
cannot read it.

## Run it

```sh
python3 relay.py 127.0.0.1 8090
```

Put it behind HTTPS at a hostname you control. Any reverse proxy works; the
daemon only ever speaks `http://` to what is in front of it, and the phone
speaks `https://` to the proxy.

On a machine with systemd, as a user unit (`~/.config/systemd/user/clipsync-relay.service`):

```ini
[Unit]
Description=ClipSync relay
After=network-online.target

[Service]
WorkingDirectory=%h/clipsync-relay
ExecStart=/usr/bin/python3 %h/clipsync-relay/relay.py 127.0.0.1 8090
Restart=always
RestartSec=2

[Install]
WantedBy=default.target
```

```sh
systemctl --user enable --now clipsync-relay
loginctl enable-linger "$USER"   # so it starts at boot without a login
```

## What it keeps

Per room: a sequence counter and the last ten clips, in memory. Clips older
than 24 hours are dropped on every write, and a whole-server budget of 256 MB
evicts the oldest clips across all rooms if it is ever reached. Nothing is
written to disk and a restart loses everything.

## API

| | |
|---|---|
| `GET /health` | `{"ok": true, "rooms": N}` |
| `POST /send?room=<id>` | body `{"n": "<nonce>", "c": "<ciphertext>", "ts": <seconds>}`, returns `{"seq": N}` |
| `GET /recv?room=<id>&since=<seq>&wait=<seconds>` | `{"messages": [{"seq", "n", "c"}]}`, holds the request up to 20 seconds |

Sequence numbers start from the clock rather than from one, so a restart does
not strand a client that has already seen a larger number.

## What it does not do

No accounts, no authentication, no logging of content, no database. A room is
just a string the caller chooses; the only thing that makes it private is that
it is derived from a key the relay never sees.
