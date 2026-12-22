"""ChaCha20-Poly1305 (RFC 8439) in pure Python.

The Mac daemon has to stay standard-library-only, and the standard library has
no AEAD at all, so the cipher is implemented here. tests/test_crypto.py checks
it: round trips, a flipped ciphertext byte, a flipped tag, the wrong associated
data, and a truncated frame.
"""

import hmac
import struct


def _rotl32(value, count):
    return ((value << count) & 0xFFFFFFFF) | (value >> (32 - count))


def _quarter_round(state, a, b, c, d):
    state[a] = (state[a] + state[b]) & 0xFFFFFFFF
    state[d] ^= state[a]
    state[d] = _rotl32(state[d], 16)
    state[c] = (state[c] + state[d]) & 0xFFFFFFFF
    state[b] ^= state[c]
    state[b] = _rotl32(state[b], 12)
    state[a] = (state[a] + state[b]) & 0xFFFFFFFF
    state[d] ^= state[a]
    state[d] = _rotl32(state[d], 8)
    state[c] = (state[c] + state[d]) & 0xFFFFFFFF
    state[b] ^= state[c]
    state[b] = _rotl32(state[b], 7)


def chacha20_block(key, counter, nonce):
    constants = struct.unpack("<4I", b"expand 32-byte k")
    state = (list(constants) + list(struct.unpack("<8I", key)) +
             [counter & 0xFFFFFFFF] + list(struct.unpack("<3I", nonce)))
    working = state[:]
    for _ in range(10):
        _quarter_round(working, 0, 4, 8, 12)
        _quarter_round(working, 1, 5, 9, 13)
        _quarter_round(working, 2, 6, 10, 14)
        _quarter_round(working, 3, 7, 11, 15)
        _quarter_round(working, 0, 5, 10, 15)
        _quarter_round(working, 1, 6, 11, 12)
        _quarter_round(working, 2, 7, 8, 13)
        _quarter_round(working, 3, 4, 9, 14)
    out = [(working[i] + state[i]) & 0xFFFFFFFF for i in range(16)]
    return struct.pack("<16I", *out)


def chacha20_xor(key, counter, nonce, data):
    result = bytearray()
    for offset in range(0, len(data), 64):
        block = chacha20_block(key, counter + offset // 64, nonce)
        chunk = data[offset:offset + 64]
        result.extend(bytes(a ^ b for a, b in zip(chunk, block)))
    return bytes(result)


def poly1305_mac(message, key):
    r = int.from_bytes(key[:16], "little") & 0x0FFFFFFC0FFFFFFC0FFFFFFC0FFFFFFF
    s = int.from_bytes(key[16:], "little")
    prime = (1 << 130) - 5
    acc = 0
    for offset in range(0, len(message), 16):
        chunk = message[offset:offset + 16]
        number = int.from_bytes(chunk + b"\x01", "little")
        acc = ((acc + number) * r) % prime
    acc = (acc + s) & ((1 << 128) - 1)
    return acc.to_bytes(16, "little")


def _pad16(data):
    return b"\x00" * ((16 - len(data) % 16) % 16)


def _tag_input(aad, ciphertext):
    return (aad + _pad16(aad) + ciphertext + _pad16(ciphertext) +
            struct.pack("<Q", len(aad)) + struct.pack("<Q", len(ciphertext)))


def aead_encrypt(key, nonce, plaintext, aad=b""):
    one_time_key = chacha20_block(key, 0, nonce)[:32]
    ciphertext = chacha20_xor(key, 1, nonce, plaintext)
    tag = poly1305_mac(_tag_input(aad, ciphertext), one_time_key)
    return ciphertext + tag


def aead_decrypt(key, nonce, data, aad=b""):
    if len(data) < 16:
        raise ValueError("ciphertext too short")
    ciphertext, tag = data[:-16], data[-16:]
    one_time_key = chacha20_block(key, 0, nonce)[:32]
    expected = poly1305_mac(_tag_input(aad, ciphertext), one_time_key)
    if not hmac.compare_digest(expected, tag):
        raise ValueError("authentication failed")
    return chacha20_xor(key, 1, nonce, ciphertext)
