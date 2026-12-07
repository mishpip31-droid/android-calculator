"""Measure output Hamming distances on a reproducible synthetic sample."""

from random import Random

from cipher import transform


def main():
    rng = Random(20261207)
    trials = [(rng.randbytes(32), rng.randbytes(32), rng.randbytes(16)) for _ in range(64)]
    print("Rounds | min changed bits | mean | max")
    for rounds in (1, 2, 4, 8, 24):
        distances = []
        for block, key, tweak in trials:
            baseline = int.from_bytes(transform(block, key, tweak, rounds=rounds), "little")
            word = int.from_bytes(block, "little")
            for bit in range(256):
                modified = (word ^ (1 << bit)).to_bytes(32, "little")
                encrypted = transform(modified, key, tweak, rounds=rounds)
                distances.append((baseline ^ int.from_bytes(encrypted, "little")).bit_count())
        print(f"{rounds:>6} | {min(distances):>16} | {sum(distances) / len(distances):.2f} | {max(distances)}")


if __name__ == "__main__":
    main()
