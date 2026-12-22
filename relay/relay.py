#!/usr/bin/env python3
"""ClipSync relay: HTTP long-poll relay for end-to-end encrypted clipboard frames.

The relay never sees plaintext: it stores a room id and opaque ciphertext only.
In memory, no database, last 10 messages per room kept for 24 hours.

  GET  /health                          -> {"ok":true,"rooms":N}
  POST /send?room=<id>   {"n","c","ts"} -> {"seq":N}
  GET  /recv?room=<id>&since=<seq>      -> {"messages":[{"seq","n","c"}]}  (holds up to 20 s)
"""
import json, sys, threading, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

LOCK = threading.Condition()
ROOMS = {}
KEEP = 10
TTL = 24 * 3600
MAX_C = 1_600_000
MAX_ROOMS = 1000
MAX_TOTAL_BYTES = 256 * 1024 * 1024
HOLD = 4.0


def now():
    return time.time()


def seq_base():
    """Sequence numbers start from the clock, not from 1, so that a relay
    restart never leaves a client waiting for a number it has already passed."""
    return int(time.time()) - 1735689600


def prune(st, nowt):
    st["msgs"] = [m for m in st["msgs"] if nowt - m["ts"] <= TTL][-KEEP:]


def total_bytes():
    return sum(len(m["c"]) for st in ROOMS.values() for m in st["msgs"])


def evict_to_budget():
    """Ten clips of a megabyte each is fine; a thousand rooms of them is not.
    Keep the whole relay under a fixed budget by dropping the oldest message
    wherever it lives."""
    while total_bytes() > MAX_TOTAL_BYTES:
        oldest = None
        for st in ROOMS.values():
            if st["msgs"]:
                head = st["msgs"][0]
                if oldest is None or head["ts"] < oldest[0]["ts"]:
                    oldest = (head, st)
        if oldest is None:
            return
        oldest[1]["msgs"].pop(0)


class Handler(BaseHTTPRequestHandler):
    server_version = "ClipSyncRelay/0.2"
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        sys.stderr.write("%s %s\n" % (time.strftime("%H:%M:%S"), fmt % args))

    def _send(self, code, obj):
        body = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _room(self, q):
        room = (q.get("room") or [""])[0].strip()
        if not room or len(room) > 128 or any(ch not in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_." for ch in room):
            return None
        return room

    def do_GET(self):
        u = urlparse(self.path)
        q = parse_qs(u.query)
        if u.path == "/health":
            with LOCK:
                return self._send(200, {"ok": True, "rooms": len(ROOMS)})
        if u.path != "/recv":
            return self._send(404, {"error": "not found"})
        room = self._room(q)
        if room is None:
            return self._send(400, {"error": "room required"})
        try:
            since = int((q.get("since") or ["0"])[0])
        except ValueError:
            since = 0
        deadline = now() + HOLD
        with LOCK:
            while True:
                st = ROOMS.get(room)
                if st:
                    prune(st, now())
                    out = [m for m in st["msgs"] if m["seq"] > since]
                    if out:
                        return self._send(200, {"messages": out})
                remaining = deadline - now()
                if remaining <= 0:
                    return self._send(200, {"messages": []})
                LOCK.wait(min(remaining, 5.0))

    def do_POST(self):
        u = urlparse(self.path)
        q = parse_qs(u.query)
        if u.path != "/send":
            return self._send(404, {"error": "not found"})
        room = self._room(q)
        if room is None:
            return self._send(400, {"error": "room required"})
        try:
            n = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            n = 0
        if n <= 0 or n > MAX_C + 4096:
            return self._send(413, {"error": "bad length"})
        try:
            body = json.loads(self.rfile.read(n))
        except Exception:
            return self._send(400, {"error": "bad json"})
        c = body.get("c")
        if not isinstance(c, str) or not c or len(c) > MAX_C:
            return self._send(400, {"error": "c required"})
        msg = {"n": body.get("n"), "c": c, "ts": body.get("ts") or now()}
        with LOCK:
            if room not in ROOMS and len(ROOMS) >= MAX_ROOMS:
                return self._send(429, {"error": "too many rooms"})
            st = ROOMS.setdefault(room, {"seq": seq_base(), "msgs": []})
            st["seq"] += 1
            msg["seq"] = st["seq"]
            st["msgs"].append(msg)
            prune(st, now())
            evict_to_budget()
            LOCK.notify_all()
            return self._send(200, {"seq": msg["seq"]})


def main():
    host = sys.argv[1] if len(sys.argv) > 1 else "127.0.0.1"
    port = int(sys.argv[2]) if len(sys.argv) > 2 else 8090
    srv = ThreadingHTTPServer((host, port), Handler)
    srv.daemon_threads = True
    sys.stderr.write("%s relay listening on %s:%d\n" % (time.strftime("%H:%M:%S"), host, port))
    sys.stderr.flush()
    srv.serve_forever()


if __name__ == "__main__":
    main()
