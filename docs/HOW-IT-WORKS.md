# How ClipSync works

Two devices, one key, one relay that cannot read anything.

## The key

Pairing produces a random 32-byte key that both devices keep. Everything else
is derived from it:

- **room id**: `sha256("clipsync-room" || key)[:32]` as hex. This is the only
  thing the relay learns, and it is not reversible.
- **message key**: `sha256("clipsync-msg" || key)`, used as the ChaCha20 key.

The room id being a hash matters: the relay cannot compute it from a key it
does not have, and an attacker cannot enumerate rooms without the key.

## The clip

A clip is a JSON object:

```json
{"kind": "text",  "text": "..."}
{"kind": "image", "mime": "image/png", "data": "<base64>"}
```

It is sealed with ChaCha20-Poly1305 under the message key, with a fresh 12-byte
nonce, and the room id as associated data, so a message cannot be replayed into
another room. The sealed frame posted to the relay is:

```json
{"n": "<base64 nonce>", "c": "<base64 ciphertext and tag>", "ts": 1766...}
```

The relay adds a sequence number and hands it out. Nothing else.

## Pairing with no shared network

The Mac invents the key. It needs to get it to the phone without a shared
network, without an account, and without the relay learning it.

1. The Mac picks an eight-character code from an alphabet without look-alikes
   (`23456789ABCDEFGHJKLMNPQRSTUVWXYZ`), so it survives being read out loud.
2. It derives a **pair room** and a **pair key** from the code:
   `pair-room = "pair-" + sha256("clipsync-pair|" + CODE)[:24]`
   `pair-key  = sha256("clipsync-pair-key|" + CODE)`
3. It posts the real key, sealed under the pair key, into the pair room.
4. The phone does the same derivation from the code it was given, reads the
   pair room, unseals the key, and posts back a sealed `"claimed"`.
5. Both sides now hold the same 32-byte key and switch to the real room.

What an eavesdropper gets: a room id, and a ciphertext they would have to break
the pair key to open. The pair key is a hash of a code with roughly 40 bits of
entropy, and the room it is used in is itself derived from the code, so a
guesser has to find the room first. A code that is never claimed expires.

The code is single-use and short-lived: the Mac gives up after ten minutes, and
the relay drops the message after 24 hours.

## Transports

Only one: HTTPS to the relay, long-polled. There is no LAN transport in this
version. The relay holds a request open for four seconds, so a clip is picked
up within about one hold, and the client resumes from its last sequence number
after a restart so it never replays old clips over your clipboard.

## The relay

One Python file, standard library only, no database. In memory it keeps, per
room: a sequence counter and the last ten clips. Clips older than 24 hours are
dropped on every write. A restart loses everything, which is why sequence
numbers start from the clock rather than from one: a client that has seen
sequence 62,000,000 does not get stranded by a relay that restarts at one.

## What each side does with the clipboard

**Mac.** A timer watches the pasteboard change count every half second. A
change becomes a clip: text as UTF-8, or an image as PNG (TIFF is converted
with `sips`). A clip arriving from the phone is written to the pasteboard and
then read back, because the pasteboard re-encodes images; the read-back value
is what stops the daemon from sending the same picture straight back.

**Android.** Android 10 and later do not let a background app read the
clipboard, and it does not even tell it that a copy happened. ClipSync uses an
accessibility service, which the user enables once, to notice the moment: a
copy click, or the system's own clipboard preview window. It then raises a
one-pixel focusable window for a fraction of a second, reads the clipboard,
sends it, and removes the window. The accessibility service never reads the
screen contents.

## Size and retention

A clip is capped at 1 MB on both ends, checked before it is sealed, and refused
with a plain message rather than dropped. History is ten entries on each device
and ten per room on the relay; the relay also holds a whole-server budget so a
thousand rooms cannot exhaust the machine.
