import struct
import unittest

from static_vertex_uv import pack_uv, vertex_uv_shader


def f32(value):
    return struct.unpack('f', struct.pack('f', value))[0]


class StaticVertexUVTest(unittest.TestCase):
    def assert_roundtrip(self, rows):
        words, bits, scales = pack_uv(rows)
        for word, expected in zip(words, rows):
            actual = (f32(f32(word & ((1 << bits[0]) - 1)) / scales[0]),
                      f32(f32((word >> bits[0]) & ((1 << bits[1]) - 1)) / scales[1]),
                      word >> sum(bits[:2]))
            self.assertEqual(actual, tuple(f32(float(f'{v:.10f}')) for v in expected))

    def test_integer_and_binary_fractional_coordinates(self):
        self.assert_roundtrip([(0, 0, 0), (255, 511, 5), (1.25, 12.5, 2), (0.03125, 9.75, 1)])

    def test_full_32_bit_word(self):
        rows = [(65535, 8191, 5), (0, 0, 0)]
        self.assert_roundtrip(rows)
        self.assertEqual(sum(pack_uv(rows)[1]), 32)

    def test_large_integer_float_conversion(self):
        self.assert_roundtrip([(2 ** 24, 1, 5), (2 ** 24 - 1, 0, 0)])
        self.assertIsNone(pack_uv([(2 ** 24 + 1, 1, 5)]))

    def test_fraction_and_range_overflow_keep_float_table(self):
        for rows in [[(0.1, 1, 0)], [(-1.5, 8, 5)], [(65536, 8192, 5)], [(1 / 131072, 1, 0)]]:
            with self.subTest(rows=rows):
                self.assertIsNone(pack_uv(rows))
                code, storage = vertex_uv_shader(rows)
                self.assertEqual(storage, 'float-indexed')
                self.assertIn('mapFloatUV[', code)
                self.assertIn(f'{rows[0][0]:.10f}', code)

    def test_odd_vertex_count_pads_without_changing_coordinates(self):
        rows = [(1, 2, 0), (3, 4, 1), (5, 6, 2), (7, 8, 3), (9, 10, 4)]
        self.assert_roundtrip(rows)
        code, storage = vertex_uv_shader(rows)
        self.assertEqual(storage, 'packed-direct')
        self.assertIn('0u,0u,0u)', code)
        self.assertNotIn('mapFloatUV', code)

    def test_invalid_face_is_rejected(self):
        for face in (0.5, 6):
            with self.assertRaises(ValueError):
                pack_uv([(1, 2, face)])


if __name__ == '__main__':
    unittest.main()
