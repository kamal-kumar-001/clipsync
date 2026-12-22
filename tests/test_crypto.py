"""Checks the AEAD the Mac daemon uses.

Run: python3 tests/test_crypto.py

The standard library has no AEAD, so ChaCha20-Poly1305 is implemented in
mac/clipsync_crypto.py. These tests are the things that would go wrong
silently if it were subtly wrong: a round trip, a tampered ciphertext, a
tampered tag, a wrong associated data, and a truncated frame.
"""

import os
import sys

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "mac"))

import clipsync_crypto as crypto  # noqa: E402


def check(name, condition):
    if not condition:
        raise SystemExit("FAIL: %s" % name)
    print("ok: %s" % name)


def main():
    key = bytes(range(32))
    nonce = bytes(range(12))
    aad = b"room-id-for-the-test"

    plaintext = b"the quick brown fox" * 10
    sealed = crypto.aead_encrypt(key, nonce, plaintext, aad)
    check("round trip", crypto.aead_decrypt(key, nonce, sealed, aad) == plaintext)

    empty = crypto.aead_encrypt(key, nonce, b"", aad)
    check("empty plaintext", crypto.aead_decrypt(key, nonce, empty, aad) == b"")

    flipped = bytearray(sealed)
    flipped[0] ^= 0x01
    try:
        crypto.aead_decrypt(key, nonce, bytes(flipped), aad)
        check("tampered ciphertext rejected", False)
    except ValueError:
        check("tampered ciphertext rejected", True)

    flipped_tag = bytearray(sealed)
    flipped_tag[-1] ^= 0x01
    try:
        crypto.aead_decrypt(key, nonce, bytes(flipped_tag), aad)
        check("tampered tag rejected", False)
    except ValueError:
        check("tampered tag rejected", True)

    try:
        crypto.aead_decrypt(key, nonce, sealed, b"another-room")
        check("wrong associated data rejected", False)
    except ValueError:
        check("wrong associated data rejected", True)

    try:
        crypto.aead_decrypt(key, nonce, sealed[:-1], aad)
        check("truncated frame rejected", False)
    except ValueError:
        check("truncated frame rejected", True)

    big = os.urandom(1_000_000)
    sealed_big = crypto.aead_encrypt(key, nonce, big, aad)
    check("one megabyte round trip", crypto.aead_decrypt(key, nonce, sealed_big, aad) == big)


if __name__ == "__main__":
    main()
