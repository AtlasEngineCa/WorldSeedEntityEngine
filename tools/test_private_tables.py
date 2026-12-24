import unittest

from private_tables import const_tables, private_tables


class PrivateTablesTest(unittest.TestCase):
    def test_global_arrays_lose_const(self):
        source = (
            'const uvec4 g1_mapDigits[]=uvec4[](uvec4(1u,2u,3u,4u));\n'
            'const vec4[] playerSubUvs = vec4[](vec4(0.0));\n'
            'const int packedSampleBytes[8]=int[](0,3,12,6,9,7,8,6);\n'
        )
        self.assertEqual(
            private_tables(source),
            'uvec4 g1_mapDigits[]=uvec4[](uvec4(1u,2u,3u,4u));\n'
            'vec4[] playerSubUvs = vec4[](vec4(0.0));\n'
            'int packedSampleBytes[8]=int[](0,3,12,6,9,7,8,6);\n',
        )

    def test_scalars_and_function_locals_are_left_alone(self):
        source = (
            'const float SCALE=2.0;\n'
            'void main(){\n'
            '    const int local[2]=int[](1,2);\n'
            '}\n'
        )
        self.assertEqual(private_tables(source), source)

    def test_arrays_read_by_other_constants_stay_const(self):
        source = (
            'const int sizes[]=int[](4,8);\n'
            'const int FIRST=sizes[0];\n'
            'const int offsets[]=int[](1,2);\n'
            'const int derived[]=int[](offsets[1],3);\n'
            'const int free[]=int[](5);\n'
        )
        result = private_tables(source)
        self.assertIn('const int sizes[]', result)
        self.assertIn('const int offsets[]', result)
        # derived reads offsets, but nothing reads derived, so it can be private.
        self.assertIn('\nint derived[]', result)
        self.assertIn('\nint free[]', result)

    def test_source_without_arrays_is_unchanged(self):
        source = '#version 330\nvoid main(){}\n'
        self.assertEqual(private_tables(source), source)
        self.assertEqual(const_tables(source), source)

    def test_const_tables_restores_const_and_is_idempotent(self):
        original = (
            'const uvec4 g1_mapDigits[]=uvec4[](uvec4(1u,2u,3u,4u));\n'
            'const vec4[] playerSubUvs = vec4[](vec4(0.0));\n'
            'const int packedSampleBytes[8]=int[](0,3,12,6,9,7,8,6);\n'
            'uniform sampler2D Sampler0;\n'
            'void main(){\n'
            '    int local[2]=int[](1,2);\n'
            '}\n'
        )
        priv = private_tables(original)
        self.assertNotIn('const uvec4', priv)
        restored = const_tables(priv)
        self.assertEqual(restored, original)
        self.assertEqual(const_tables(restored), original)


if __name__ == '__main__':
    unittest.main()
