import unittest
from random import Random

from cipher import transform


class CipherTest(unittest.TestCase):
    def test_round_trip(self):
        rng = Random(20261207)
        for rounds in (1, 2, 4, 8, 24):
            for _ in range(100):
                block = rng.randbytes(32)
                key = rng.randbytes(32)
                tweak = rng.randbytes(16)
                encrypted = transform(block, key, tweak, rounds=rounds)
                self.assertEqual(block, transform(encrypted, key, tweak, decrypt=True, rounds=rounds))

    def test_regression_vector(self):
        block = bytes(range(32))
        encrypted = transform(block, block, bytes(range(16)))
        self.assertEqual(
            "3eb64611fb966e6390e3be5f72e24fb0cbb630eac86e8805453032ff7274cdac",
            encrypted.hex(),
        )

    def test_public_tweak_changes_output_for_the_reference_input(self):
        block = bytes(32)
        key = bytes(32)
        self.assertNotEqual(transform(block, key, bytes(16)), transform(block, key, bytes([1]) * 16))

    def test_invalid_inputs(self):
        for inputs in ((bytes(31), bytes(32), bytes(16)),
                       (bytes(32), bytes(31), bytes(16)),
                       (bytes(32), bytes(32), bytes(15))):
            with self.assertRaises(ValueError):
                transform(*inputs)
        for rounds in (0, 25):
            with self.assertRaises(ValueError):
                transform(bytes(32), bytes(32), bytes(16), rounds=rounds)


if __name__ == "__main__":
    unittest.main()
