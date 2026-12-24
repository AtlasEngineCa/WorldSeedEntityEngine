"""Exercise adaptive texture selection and the finer dictionary's capacity limit."""
from pathlib import Path
import tempfile
import unittest

import numpy as np
from PIL import Image

from static_texture_shader import generate


class StaticTextureSelectionTest(unittest.TestCase):
    def test_repeated_small_tiles_choose_exact_smaller_program(self):
        rng = np.random.default_rng(603)
        palette = rng.integers(0, 256, (32, 4), dtype='u1')
        patterns = rng.integers(0, 32, (128, 2, 2))
        tiled = patterns[rng.integers(0, 128, (128, 128))]
        pixels = palette[tiled.transpose(0, 2, 1, 3).reshape(256, 256)]
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'texture.png'
            Image.fromarray(pixels).save(path)
            actual = generate(path)
            self.assertEqual(actual, generate(path, 2))
            self.assertLess(len(actual[0]), len(generate(path, 4)[0]) * .9)

    def test_full_dictionary_and_recovery_with_smaller_tiles(self):
        ids = np.arange(257 * 256, dtype=np.uint32)
        digits = (ids[:, None] >> (2 * np.arange(16))) & 3
        pixels = digits.reshape(257, 256, 4, 4).transpose(0, 2, 1, 3).reshape(1028, 1024)
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'tiles.png'
            Image.fromarray(pixels[:1024].astype('u1')).save(path)
            self.assertEqual(generate(path, 4)[1]['unique_tiles'], 65536)
            Image.fromarray(pixels.astype('u1')).save(path)
            self.assertEqual(generate(path)[1]['tile_size'], 2)

    def test_small_texture_keeps_existing_program(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'texture.png'
            Image.fromarray(np.zeros((1, 1, 4), dtype='u1')).save(path)
            self.assertEqual(generate(path), generate(path, 4))

    def test_finer_dictionary_overflow_preserves_valid_existing_texture(self):
        rng = np.random.default_rng(603)
        palette = rng.integers(0, 256, (32, 4), dtype='u1')
        pixels = palette[rng.integers(0, 32, (600, 600))]
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'texture.png'
            Image.fromarray(pixels).save(path)
            with self.assertRaisesRegex(ValueError, 'too many unique tiles'):
                generate(path, 2)
            self.assertEqual(generate(path), generate(path, 4))


if __name__ == '__main__':
    unittest.main()
