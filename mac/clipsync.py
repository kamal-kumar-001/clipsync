#!/usr/bin/env python3
"""ClipSync daemon for macOS 12+ (Intel or Apple Silicon).

Shares the Mac clipboard with an Android phone over the local network, and over
a relay when the two are not on the same network. Text and screenshots, up to
a megabyte a clip.

Transport 1, LAN: the phone connects to this daemon over TLS. The daemon's
self-signed certificate is pinned by the phone, and the six-character pairing
code is the first six hex characters of that certificate's fingerprint.

Transport 2, cloud: the same phone talks to a relay through a long-poll. The
relay only ever holds ciphertext: the two devices share a 32-byte key, and the
room id and the message key are both derived from it.

Pairing works with no shared network. The Mac invents the key and an
eight-character code, shows the code, and posts the key to the relay sealed
under a key derived from the code. The phone claims it, acknowledges, and both
ends keep only the 32-byte key. The code alone never yields the key.

Python 3.8+, standard library only. No Xcode, no pip.
"""

import argparse
import base64
import collections
import secrets
import hashlib
import json
import os
import socket
import ssl
import struct
import subprocess
import sys
import threading
import time
import urllib.parse
import urllib.request

import clipsync_crypto as crypto

APP_DIR = os.path.expanduser("~/Library/Application Support/ClipSync")
DEFAULT_CERT = os.path.join(APP_DIR, "cert.pem")
DEFAULT_KEY = os.path.join(APP_DIR, "key.pem")
DEFAULT_CLOUD_KEY = os.path.join(APP_DIR, "cloud.key")
DEFAULT_CONFIG = os.path.join(APP_DIR, "config.json")
DEFAULT_HISTORY = os.path.join(APP_DIR, "history.json")
MAX_FRAME = 2 * 1024 * 1024
DEFAULT_PORT = 47823
HISTORY_LIMIT = 10
MAX_CLIP_BYTES = 1000000
SETTLE_SECONDS = 6.0
QUEUE_LIMIT = 20
QUEUE_TTL = 24 * 3600


def log(message):
    # stderr, so that --init and --print-code keep stdout to the code alone.
    # launchd points both StandardOutPath and StandardErrorPath at the log file.
    sys.stderr.write("%s %s\n" % (time.strftime("%H:%M:%S"), message))
    sys.stderr.flush()


# --- clipboard backends ----------------------------------------------------

class PbClipboard(object):
    """The real thing: pbcopy and pbpaste, which ship with macOS."""

    IMAGE_TMP = "/tmp/clipsync-clip.png"

    def _clipboard_data(self, kind):
        out = subprocess.run(["/usr/bin/osascript", "-e",
                              "get the clipboard as \u00abclass %s\u00bb" % kind],
                             stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=5)
        if out.returncode != 0:
            return None
        raw = out.stdout.decode("utf-8", "replace").strip()
        marker = "\u00abdata %s" % kind
        if not raw.startswith(marker) or not raw.endswith("\u00bb"):
            return None
        try:
            return bytes.fromhex(raw[len(marker):-1])
        except ValueError:
            return None

    def read_image(self):
        """PNG bytes if the clipboard holds an image, else None."""
        data = self._clipboard_data("PNGf")
        if data is None:
            tiff = self._clipboard_data("TIFF")
            if tiff is None:
                return None
            try:
                src = self.IMAGE_TMP + ".tiff"
                with open(src, "wb") as fh:
                    fh.write(tiff)
                subprocess.run(["/usr/bin/sips", "-s", "format", "png", src,
                                "--out", self.IMAGE_TMP],
                               capture_output=True, timeout=15)
                with open(self.IMAGE_TMP, "rb") as fh:
                    data = fh.read()
            except Exception as exc:
                log("could not convert the clipboard image: %s" % exc)
                return None
        return data or None

    def write_image(self, data):
        try:
            with open(self.IMAGE_TMP, "wb") as fh:
                fh.write(data)
            subprocess.run(["/usr/bin/osascript", "-e",
                            'set the clipboard to (read (POSIX file "%s") as \u00abclass PNGf\u00bb)'
                            % self.IMAGE_TMP],
                           capture_output=True, timeout=15)
        except Exception as exc:
            log("could not set the clipboard image: %s" % exc)

    def read(self):
        try:
            out = subprocess.run(["pbpaste"], stdout=subprocess.PIPE, timeout=5)
            return out.stdout.decode("utf-8", "replace")
        except Exception as exc:
            log("pbpaste failed: %s" % exc)
            return ""

    def write(self, text):
        try:
            subprocess.run(["pbcopy"], input=text.encode("utf-8"), timeout=5)
        except Exception as exc:
            log("pbcopy failed: %s" % exc)


class FileClipboard(object):
    """A file standing in for the clipboard, so the protocol can be tested
    on a machine that has no pbcopy."""

    def __init__(self, path):
        self.path = path

    def read(self):
        try:
            with open(self.path, "r", encoding="utf-8") as fh:
                return fh.read()
        except FileNotFoundError:
            return ""

    def write(self, text):
        tmp = self.path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as fh:
            fh.write(text)
        os.replace(tmp, self.path)

    def read_image(self):
        return None

    def write_image(self, data):
        with open(self.path + ".png", "wb") as fh:
            fh.write(data)


# --- certificate, pairing code, cloud key ---------------------------------

def ensure_cert(cert, key):
    """Create the certificate once, even if several processes start together.

    Two processes racing here would each generate a certificate and one would
    overwrite the other, so the code printed by one would not be the code the
    daemon is serving. A lock file serialises them, the existence check is
    repeated after the lock is held, and the files land by rename so no reader
    ever sees a half-written certificate.
    """
    if os.path.exists(cert) and os.path.exists(key):
        return
    os.makedirs(os.path.dirname(cert), exist_ok=True)
    import fcntl
    lock_path = cert + ".lock"
    with open(lock_path, "w") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        if os.path.exists(cert) and os.path.exists(key):
            return
        log("creating a self-signed certificate in %s" % os.path.dirname(cert))
        tmp_key = key + ".tmp"
        tmp_cert = cert + ".tmp"
        subprocess.run(
            ["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
             "-keyout", tmp_key, "-out", tmp_cert, "-days", "3650",
             "-subj", "/CN=clipsync"],
            check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        os.replace(tmp_key, key)
        os.replace(tmp_cert, cert)


def fingerprint(cert_path):
    with open(cert_path, "rb") as fh:
        pem = fh.read().decode("ascii")
    der = ssl.PEM_cert_to_DER_cert(pem)
    return hashlib.sha256(der).hexdigest().upper()


def pairing_code(cert_path):
    return fingerprint(cert_path)[:6]


def load_or_create_cloud_key(path):
    if os.path.exists(path):
        with open(path, "rb") as fh:
            key = fh.read()
        if len(key) == 32:
            return key
    key = os.urandom(32)
    os.makedirs(os.path.dirname(path), exist_ok=True)
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "wb") as fh:
        fh.write(key)
    log("created a cloud key in %s" % path)
    return key


PAIR_ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"


def pair_room(code):
    return "pair-" + hashlib.sha256(("clipsync-pair|" + code).encode()).hexdigest()[:24]


def pair_key(code):
    return hashlib.sha256(("clipsync-pair-key|" + code).encode()).digest()


def pair_seal(key, room, text):
    nonce = os.urandom(12)
    sealed = crypto.aead_encrypt(key, nonce, text.encode(), room.encode())
    return base64.b64encode(nonce + sealed).decode("ascii")


def pair_unseal(key, room, blob):
    raw = base64.b64decode(blob)
    return crypto.aead_decrypt(key, raw[:12], raw[12:], room.encode()).decode()


def relay_json(url, data=None, timeout=40):
    headers = {"User-Agent": "clipsync-daemon"}
    if data is None:
        request = urllib.request.Request(url, headers=headers)
    else:
        headers["Content-Type"] = "application/json"
        request = urllib.request.Request(url, data=data, method="POST", headers=headers)
    with urllib.request.urlopen(request, timeout=timeout) as response:
        return json.loads(response.read().decode("utf-8"))


def notify(text):
    try:
        subprocess.run(["/usr/bin/osascript", "-e",
                        'display notification "%s" with title "ClipSync"' % text.replace('"', "'")],
                       capture_output=True, timeout=10)
    except Exception:
        pass


def relay_pair(relay_url, key_path, minutes=10):
    """Invent a key, show a code, and wait for a phone to claim it over the relay."""
    base = relay_url.rstrip("/")
    key = os.urandom(32)
    code = "".join(secrets.choice(PAIR_ALPHABET) for _ in range(8))
    room = pair_room(code)
    derived = pair_key(code)
    try:
        relay_json("%s/send?room=%s" % (base, room),
                   data=json.dumps({"n": "pair-key",
                                    "c": pair_seal(derived, room, key.hex()),
                                    "ts": time.time()}).encode("utf-8"))
    except Exception as exc:
        log("pairing: could not reach the relay (%s)" % exc)
        return None
    log("pairing code: %s (enter it on the phone within %d minutes)" % (code, minutes))
    notify("Pairing code %s" % code)
    since = 0
    deadline = time.time() + minutes * 60
    while time.time() < deadline:
        try:
            body = relay_json("%s/recv?room=%s&since=%d&wait=8" % (base, room, since))
        except Exception:
            time.sleep(3)
            continue
        for message in body.get("messages", []):
            since = max(since, int(message.get("seq", 0)))
            if message.get("n") == "pair-key":
                continue
            try:
                text = pair_unseal(derived, room, message.get("c", ""))
            except Exception:
                continue
            if text != "claimed":
                continue
            os.makedirs(os.path.dirname(key_path), exist_ok=True)
            fd = os.open(key_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
            with os.fdopen(fd, "wb") as fh:
                fh.write(key)
            log("paired: key written to %s" % key_path)
            notify("Paired")
            return key
    log("pairing: nobody claimed the code")
    return None


def read_cloud_key(path):
    try:
        with open(path, "rb") as fh:
            key = fh.read()
        return key if len(key) == 32 else None
    except Exception:
        return None


def room_id(key):
    return hashlib.sha256(b"clipsync-room" + key).hexdigest()[:32]


def message_key(key):
    return hashlib.sha256(b"clipsync-msg" + key).digest()


def seal(key, room, clip_payload):
    nonce = os.urandom(12)
    payload = json.dumps({"type": "clip", "payload": clip_payload}).encode("utf-8")
    sealed = crypto.aead_encrypt(message_key(key), nonce, payload, room.encode("ascii"))
    return {"n": base64.b64encode(nonce).decode("ascii"),
            "c": base64.b64encode(sealed).decode("ascii")}


def unseal(key, room, message):
    nonce = base64.b64decode(message["n"])
    sealed = base64.b64decode(message["c"])
    payload = crypto.aead_decrypt(message_key(key), nonce, sealed, room.encode("ascii"))
    return json.loads(payload.decode("utf-8"))


# --- framing ---------------------------------------------------------------

def write_frame(conn, obj):
    payload = json.dumps(obj).encode("utf-8")
    conn.sendall(struct.pack("!I", len(payload)) + payload)


def read_frame(conn):
    header = recv_exact(conn, 4)
    if header is None:
        return None
    (length,) = struct.unpack("!I", header)
    if length <= 0 or length > MAX_FRAME:
        return None
    body = recv_exact(conn, length)
    if body is None:
        return None
    return json.loads(body.decode("utf-8"))


def recv_exact(conn, count):
    chunks = []
    remaining = count
    while remaining > 0:
        chunk = conn.recv(remaining)
        if not chunk:
            return None
        chunks.append(chunk)
        remaining -= len(chunk)
    return b"".join(chunks)


# --- state -----------------------------------------------------------------

class State(object):
    """Everything the two transports share: the live LAN connection, the last
    value seen from the other side, the queue for when nothing is reachable,
    and the local history."""

    def __init__(self, clip, history_path):
        self.lock = threading.Lock()
        self.conn = None
        self.last_from_remote = None
        self.last_sent = None
        self.since = 0
        self.image_applied_at = 0.0
        self.queue = collections.deque(maxlen=QUEUE_LIMIT)
        self.history = []
        self.history_path = history_path
        self.sync_path = os.path.join(os.path.dirname(history_path) or ".",
                                      "sync-state.json")
        self.cloud = None
        self.lan_online = False
        self.load_history()
        self.load_sync_state()

    # -- what survives a restart
    def load_sync_state(self):
        """The clipboard and the relay both outlive this process. Remembering
        what we last saw on either side is what stops a restart from putting
        the clipboard back on the wire or replaying the room's last ten clips
        over the top of it."""
        try:
            with open(self.sync_path, "r", encoding="utf-8") as fh:
                saved = json.load(fh)
        except Exception:
            return
        self.last_from_remote = saved.get("last_from_remote") or None
        self.last_sent = saved.get("last_sent") or None
        try:
            self.since = int(saved.get("since") or 0)
        except Exception:
            self.since = 0

    def save_sync_state(self):
        saved = {"last_from_remote": self.last_from_remote,
                 "last_sent": self.last_sent,
                 "since": self.since}
        try:
            temporary = self.sync_path + ".tmp"
            with open(temporary, "w", encoding="utf-8") as fh:
                json.dump(saved, fh)
            os.replace(temporary, self.sync_path)
        except Exception as exc:
            log("could not save sync state: %s" % exc)

    # -- history
    def load_history(self):
        try:
            with open(self.history_path, "r", encoding="utf-8") as fh:
                self.history = json.load(fh)[-HISTORY_LIMIT:]
        except Exception:
            self.history = []

    def remember(self, payload, direction):
        entry = {"ts": time.time(), "direction": direction,
                 "kind": payload.get("kind", "text")}
        if entry["kind"] == "image":
            entry["text"] = "image %d KB" % (len(payload.get("data", "")) * 3 // 4 // 1024)
        else:
            entry["text"] = payload.get("text", "")[:4000]
        with self.lock:
            self.history.append(entry)
            self.history = self.history[-HISTORY_LIMIT:]
            snapshot = list(self.history)
        try:
            os.makedirs(os.path.dirname(self.history_path), exist_ok=True)
            with open(self.history_path, "w", encoding="utf-8") as fh:
                json.dump(snapshot, fh)
        except Exception as exc:
            log("could not write history: %s" % exc)

    # -- lan
    def set_conn(self, conn):
        with self.lock:
            old = self.conn
            self.conn = conn
            self.lan_online = conn is not None
        if old is not None and old is not conn:
            try:
                old.close()
            except Exception:
                pass

    def send_lan(self, obj):
        with self.lock:
            conn = self.conn
        if conn is None:
            return False
        try:
            write_frame(conn, obj)
            return True
        except Exception:
            self.set_conn(None)
            return False

    # -- delivery
    def deliver(self, payload):
        frame = {"type": "clip", "payload": payload, "ts": time.time()}
        signature = payload_signature(payload)
        # Claim the signature before the send: the relay can hand our own clip
        # back before the send call returns, and that copy must not be applied.
        self.last_sent = signature
        self.save_sync_state()
        if self.send_lan(frame):
            return "lan"
        if self.cloud is not None and self.cloud.send(payload):
            return "cloud"
        self.last_sent = None
        self.save_sync_state()
        self.queue.append({"ts": time.time(), "payload": payload})
        return "queued"

    def flush_queue(self):
        if not self.queue:
            return
        while self.queue:
            item = self.queue[0]
            if time.time() - item["ts"] > QUEUE_TTL:
                self.queue.popleft()
                continue
            payload = item["payload"]
            signature = payload_signature(payload)
            frame = {"type": "clip", "payload": payload, "ts": item["ts"]}
            if self.send_lan(frame):
                self.last_sent = signature
                self.queue.popleft()
                self.remember(payload, "mac")
                continue
            if self.cloud is not None and self.cloud.send(payload):
                self.last_sent = signature
                self.queue.popleft()
                self.remember(payload, "mac")
                continue
            break
        log("queue: %d left" % len(self.queue))

    def apply_remote(self, payload, clip, origin):
        if not payload:
            return False
        signature = payload_signature(payload)
        if signature == self.last_from_remote:
            return False
        self.last_from_remote = signature
        self.save_sync_state()
        if payload.get("kind") == "image":
            try:
                data = base64.b64decode(payload.get("data", ""))
                clip.write_image(data)
                self.remember(payload, "phone")
                log("image from %s: %d KB" % (origin, len(data) // 1024))
                # The pasteboard re-encodes what it is given, so the bytes that
                # come back are not the bytes that arrived, and the re-encode
                # does not finish at a fixed moment. Read until two reads in a
                # row agree, and treat that as what not to send. The window also
                # tells the poll loop to adopt, rather than upload, an image it
                # sees change while this is settling.
                self.image_applied_at = time.time()
                previous = None
                stable = None
                deadline = time.time() + 4.0
                while time.time() < deadline:
                    time.sleep(0.4)
                    try:
                        back = clip.read_image()
                    except Exception:
                        back = None
                    if not back:
                        continue
                    current = hashlib.sha256(back).hexdigest()[:16]
                    if current == previous:
                        stable = current
                        break
                    previous = current
                if stable:
                    self.last_from_remote = "image:" + stable
                self.save_sync_state()
                return True
            except Exception as exc:
                log("could not set the image: %s" % exc)
                return False
        text = payload.get("text", "")
        if not text:
            return False
        clip.write(text)
        self.remember(payload, "phone")
        log("clip from %s: %d chars" % (origin, len(text)))
        return True


def payload_signature(payload):
    if payload.get("kind") == "image":
        return "image:" + hashlib.sha256(payload.get("data", "").encode()).hexdigest()[:16]
    return "text:" + hashlib.sha256(payload.get("text", "").encode()).hexdigest()[:16]


# --- cloud transport -------------------------------------------------------

class CloudClient(object):
    """Long-poll against the relay. Holds ciphertext only; the relay never sees
    the plaintext or the key."""

    def __init__(self, base_url, key, state, clip):
        self.base_url = base_url.rstrip("/")
        self.key = key
        self.room = room_id(key)
        self.state = state
        self.clip = clip
        # Optimistic: the first long-poll can take twenty seconds to answer, and
        # sends must work before that. A failure flips this to False at once.
        self.online = True
        self.since = state.since
        self.sent_seqs = collections.deque(maxlen=200)
        self.seen_nonces = collections.deque(maxlen=500)
        self.resync = False
        self.stop = threading.Event()

    def start(self):
        threading.Thread(target=self._poll_loop, daemon=True).start()

    def _url(self, path, **params):
        query = urllib.parse.urlencode(params)
        return "%s%s?%s" % (self.base_url, path, query)

    def _poll_loop(self):
        while not self.stop.is_set():
            try:
                request = urllib.request.Request(
                    self._url("/recv", room=self.room, since=self.since, wait=8),
                    headers={"User-Agent": "clipsync-daemon"})
                with urllib.request.urlopen(request, timeout=40) as response:
                    body = json.loads(response.read().decode("utf-8"))
                if not self.online:
                    log("cloud: back online (%s)" % self.base_url)
                if self.resync:
                    # The relay may have restarted and lost its counter, so ask
                    # for the whole buffer and drop what we have already seen.
                    self.since = 0
                    self.state.since = 0
                    self.state.save_sync_state()
                    self.resync = False
                self.online = True
                self.state.flush_queue()
                for message in body.get("messages", []):
                    seq = int(message.get("seq", 0))
                    self.since = max(self.since, seq)
                    self.state.since = self.since
                    self.state.save_sync_state()
                    if seq in self.sent_seqs:
                        continue  # our own clip, coming back from the mailbox
                    nonce = message.get("n")
                    if nonce in self.seen_nonces:
                        continue
                    self.seen_nonces.append(nonce)
                    try:
                        payload = unseal(self.key, self.room, message)
                    except Exception as exc:
                        log("cloud: dropped an unreadable message: %s" % exc)
                        continue
                    if payload.get("type") == "clip":
                        clip_payload = payload.get("payload")
                        if clip_payload is None:
                            clip_payload = {"kind": "text", "text": payload.get("text", "")}
                        if payload_signature(clip_payload) == self.state.last_sent:
                            continue  # our own clip, echoed back by the relay
                        self.state.apply_remote(clip_payload, self.clip, "cloud")
                self.state.flush_queue()
            except Exception as exc:
                if self.online:
                    log("cloud: offline (%s)" % exc)
                self.online = False
                self.resync = True
                self.stop.wait(3.0)

    def send(self, payload):
        if not self.online:
            return False
        try:
            body = json.dumps(seal(self.key, self.room, payload)).encode("utf-8")
            request = urllib.request.Request(
                self._url("/send", room=self.room), data=body, method="POST",
                headers={"Content-Type": "application/json",
                         "User-Agent": "clipsync-daemon"})
            with urllib.request.urlopen(request, timeout=15) as response:
                answer = json.loads(response.read().decode("utf-8"))
            if "seq" in answer:
                self.sent_seqs.append(int(answer["seq"]))
            return True
        except Exception as exc:
            log("cloud: send failed (%s)" % exc)
            self.online = False
            return False


# --- local network ---------------------------------------------------------

def describe(payload):
    if payload.get("kind") == "image":
        return "%d KB image" % (len(payload.get("data", "")) * 3 // 4 // 1024)
    return "%d chars" % len(payload.get("text", ""))


def poll_loop(clip, state, stop, interval):
    last_seen = None
    while not stop.is_set():
        payload = None
        signature = None
        try:
            image = clip.read_image()
        except Exception as exc:
            log("clipboard image read failed: %s" % exc)
            image = None
        if image:
            signature = "image:" + hashlib.sha256(image).hexdigest()[:16]
            if len(image) > MAX_CLIP_BYTES:
                if signature != last_seen:
                    log("image too large: %d KB, not sent" % (len(image) // 1024))
            else:
                payload = {"kind": "image", "mime": "image/png",
                           "data": base64.b64encode(image).decode("ascii")}
        else:
            try:
                text = clip.read()
            except Exception as exc:
                log("clipboard read failed: %s" % exc)
                text = ""
            if text:
                payload = {"kind": "text", "text": text}
                signature = payload_signature(payload)
        if payload is not None and signature != last_seen:
            last_seen = signature
            if (signature != state.last_from_remote
                    and signature.startswith("image:")
                    and state.image_applied_at
                    and time.time() - state.image_applied_at < SETTLE_SECONDS):
                # An image we just put on the clipboard, seen in a shape the
                # pasteboard had not settled on when we last looked. Adopt it
                # instead of sending it back to the phone.
                state.last_from_remote = signature
                state.save_sync_state()
            elif signature != state.last_from_remote:
                where = state.deliver(payload)
                if where != "queued":
                    state.remember(payload, "mac")
                    log("clip to %s: %s" % (where, describe(payload)))
                else:
                    log("clip queued: %s" % describe(payload))
        elif payload is None and signature is not None:
            last_seen = signature
        time.sleep(interval)


def handle_client(conn, addr, state, clip, code, cloud_key):
    peer = addr[0]
    try:
        hello = read_frame(conn)
        if not hello or hello.get("type") != "hello":
            log("rejected %s: no hello" % peer)
            return
        supplied = str(hello.get("code", "")).strip().upper()
        if supplied != code:
            log("rejected %s: wrong pairing code" % peer)
            write_frame(conn, {"type": "hello_err", "reason": "wrong pairing code"})
            return
        write_frame(conn, {"type": "hello_ok", "device": "mac",
                           "cloud_key": base64.b64encode(cloud_key).decode("ascii")})
        state.set_conn(conn)
        log("paired with %s (%s)" % (peer, hello.get("device", "android")))
        state.flush_queue()
        # send what is on the clipboard right now, so a fresh connection is
        # immediately in sync instead of waiting for the next copy
        # send what is on the clipboard right now, unless the queue flush above
        # has just sent exactly that, so a fresh connection gets one copy of it
        current = clip.read()
        if current:
            current_payload = {"kind": "text", "text": current}
            if payload_signature(current_payload) != state.last_sent:
                write_frame(conn, {"type": "clip", "payload": current_payload,
                                   "ts": time.time()})
                state.last_from_remote = payload_signature(current_payload)
        while True:
            msg = read_frame(conn)
            if msg is None:
                log("phone %s disconnected" % peer)
                break
            if msg.get("type") == "clip":
                payload = msg.get("payload")
                if payload is None:
                    payload = {"kind": "text", "text": msg.get("text") or ""}
                state.apply_remote(payload, clip, "lan")
    except Exception as exc:
        log("connection from %s ended: %s" % (peer, exc))
    finally:
        with state.lock:
            if state.conn is conn:
                state.conn = None
                state.lan_online = False
        try:
            conn.close()
        except Exception:
            pass


def lan_ip():
    probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        probe.connect(("8.8.8.8", 80))
        return probe.getsockname()[0]
    except Exception:
        return "127.0.0.1"
    finally:
        probe.close()


def serve(args, clip, cloud_key, relay_url):
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(args.cert, args.key)
    context.minimum_version = ssl.TLSVersion.TLSv1_2

    code = pairing_code(args.cert)
    state = State(clip, args.history)

    if relay_url:
        state.cloud = CloudClient(relay_url, cloud_key, state, clip)
        state.cloud.start()
        log("cloud: relaying through %s (room %s)" % (relay_url, room_id(cloud_key)))
    else:
        log("cloud: off, no relay configured")

    stop = threading.Event()
    threading.Thread(target=poll_loop, args=(clip, state, stop, args.interval), daemon=True).start()

    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind((args.bind, args.port))
    server.listen(4)
    log("ClipSync listening on %s:%d" % (args.bind, args.port))
    log("pairing code: %s" % code)
    log("certificate sha256: %s" % fingerprint(args.cert))
    log("phone address: %s" % lan_ip())
    try:
        while True:
            raw, addr = server.accept()
            try:
                conn = context.wrap_socket(raw, server_side=True)
            except Exception as exc:
                log("TLS handshake failed from %s: %s" % (addr[0], exc))
                try:
                    raw.close()
                except Exception:
                    pass
                continue
            threading.Thread(target=handle_client,
                             args=(conn, addr, state, clip, code, cloud_key),
                             daemon=True).start()
    except KeyboardInterrupt:
        log("stopping")
    finally:
        stop.set()
        server.close()


def load_config(path):
    try:
        with open(path, "r", encoding="utf-8") as fh:
            return json.load(fh)
    except Exception:
        return {}


def save_config(path, config):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as fh:
        json.dump(config, fh, indent=2)


def main():
    parser = argparse.ArgumentParser(description="ClipSync daemon")
    parser.add_argument("--bind", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT)
    parser.add_argument("--cert", default=DEFAULT_CERT)
    parser.add_argument("--key", default=DEFAULT_KEY)
    parser.add_argument("--cloud-key", default=DEFAULT_CLOUD_KEY)
    parser.add_argument("--config", default=DEFAULT_CONFIG)
    parser.add_argument("--history", default=DEFAULT_HISTORY)
    parser.add_argument("--relay", default=None,
                        help="relay base URL, e.g. https://clipsync.example.com")
    parser.add_argument("--interval", type=float, default=0.5)
    parser.add_argument("--clipboard", choices=["pbcopy", "file"], default="pbcopy",
                        help="pbcopy on a Mac; file for testing the protocol elsewhere")
    parser.add_argument("--file", default="/tmp/clipsync-clipboard.txt",
                        help="file used when --clipboard file")
    parser.add_argument("--init", action="store_true",
                        help="create the certificate and cloud key, print the code and exit")
    parser.add_argument("--print-code", action="store_true",
                        help="print the code of the existing certificate and exit")
    parser.add_argument("--print-room", action="store_true",
                        help="print the cloud room id and exit")
    parser.add_argument("--pair", action="store_true",
                        help="show a code, wait for a phone to claim it, and exit")
    parser.add_argument("--pair-minutes", type=int, default=10,
                        help="how long a pairing code stays open")
    parser.add_argument("--set-relay", default=None,
                        help="store a relay URL in the config and exit")
    parser.add_argument("--show-history", action="store_true",
                        help="print the recent clip history and exit")
    args = parser.parse_args()

    if args.set_relay is not None:
        config = load_config(args.config)
        config["relay"] = args.set_relay
        save_config(args.config, config)
        print(args.set_relay)
        return 0

    if args.show_history:
        state = State(FileClipboard(args.file), args.history)
        for entry in state.history[-20:]:
            stamp = time.strftime("%Y-%m-%d %H:%M", time.localtime(entry["ts"]))
            text = entry["text"].replace("\n", " ")[:90]
            where = "to phone" if entry["direction"] == "mac" else "from phone"
            print("%s  %-10s  %s" % (stamp, where, text))
        return 0

    if args.print_code:
        if not (os.path.exists(args.cert) and os.path.exists(args.key)):
            sys.stderr.write("no certificate yet: run mac/install.sh first\n")
            return 3
        print(pairing_code(args.cert))
        return 0

    ensure_cert(args.cert, args.key)
    relay_url = args.relay if args.relay is not None else load_config(args.config).get("relay")

    if args.init:
        # Create the certificate if it is missing and print the LAN code. No
        # cloud key is made here: a Mac with no key pairs with a code instead.
        print(pairing_code(args.cert))
        return 0

    if args.pair:
        if not relay_url:
            sys.stderr.write("no relay configured: pass --relay or --set-relay first\n")
            return 3
        return 0 if relay_pair(relay_url, args.cloud_key, args.pair_minutes) else 1

    cloud_key = read_cloud_key(args.cloud_key)
    if cloud_key is None and relay_url:
        # A Mac with no key pairs by showing a code; it does not invent a key
        # nobody can ever learn.
        cloud_key = relay_pair(relay_url, args.cloud_key, args.pair_minutes)
    if cloud_key is None:
        cloud_key = load_or_create_cloud_key(args.cloud_key)

    if args.print_room:
        print(room_id(cloud_key))
        return 0
    clip = PbClipboard() if args.clipboard == "pbcopy" else FileClipboard(args.file)
    serve(args, clip, cloud_key, relay_url)
    return 0


if __name__ == "__main__":
    sys.exit(main())
