"""Experimental tweakable permutation on 32-byte blocks."""

from hashlib import shake_256
from struct import iter_unpack, pack, unpack

BLOCK_BYTES = 32
KEY_BYTES = 32
TWEAK_BYTES = 16
ROUNDS = 24
MASK = (1 << 64) - 1


def rotate(word, distance):
    return ((word << distance) | (word >> (64 - distance))) & MASK


def schedule(key, tweak, rounds):
    if len(key) != KEY_BYTES or len(tweak) != TWEAK_BYTES:
        raise ValueError("Expected a 32-byte key and a 16-byte public tweak")
    if not 1 <= rounds <= ROUNDS:
        raise ValueError("Round count must be between 1 and 24")
    keys = shake_256(b"Citadel research Feistel v1 keys\0" + key + tweak).digest(16 * rounds)
    route = shake_256(b"Citadel research Feistel v1 route\0" + tweak).digest(4 * rounds)
    for index, (first, second) in enumerate(iter_unpack("<QQ", keys)):
        offset = index * 4
        step = route[offset:offset + 4]
        yield first, second, bool(step[0] & 1), *(1 + value % 63 for value in step[1:])


def mix(right, step):
    key_a, key_b, swap, r1, r2, r3 = step
    a, b = right
    if swap:
        a, b = b, a
    u = rotate((a + key_a) & MASK, r1) ^ b
    v = rotate((b + key_b + u) & MASK, r2) ^ a
    return u ^ rotate(v, r3), (v + u) & MASK


def transform(block, key, tweak, *, decrypt=False, rounds=ROUNDS):
    if len(block) != BLOCK_BYTES:
        raise ValueError("Expected a 32-byte block")
    a, b, c, d = unpack("<QQQQ", block)
    left, right = (a, b), (c, d)
    steps = list(schedule(key, tweak, rounds))
    if decrypt:
        for step in reversed(steps):
            x, y = mix(left, step)
            left, right = (right[0] ^ x, right[1] ^ y), left
    else:
        for step in steps:
            x, y = mix(right, step)
            left, right = right, (left[0] ^ x, left[1] ^ y)
    return pack("<QQQQ", *left, *right)
