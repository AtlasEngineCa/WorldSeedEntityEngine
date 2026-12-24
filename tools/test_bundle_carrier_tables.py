import unittest

from carrier_directory import compact_outline_directory
from build_gpu_native_bundle import share_identical_carrier_tables


class BundleCarrierTablesTest(unittest.TestCase):
    def test_identical_tables_share_storage_without_changing_index_expressions(self):
        source = ('const int g1_outlineDirectory[]=int[](1,2,3);\n'
                  'const int g7_outlineDirectory[]=int[](1,2,3);\n'
                  'int lookup(int i){return g1_outlineDirectory[i]+g7_outlineDirectory[i*2];}\n'
                  'int g1_outlineDirectoryExtra=17;\n')
        shared = share_identical_carrier_tables(source)
        self.assertEqual(shared, ('const int shared_outlineDirectory[]=int[](1,2,3);\n'
                                 'int lookup(int i){return shared_outlineDirectory[i]+shared_outlineDirectory[i*2];}\n'
                                 'int g1_outlineDirectoryExtra=17;\n'))
        self.assertEqual(share_identical_carrier_tables(shared), shared)

    def test_distinct_data_or_types_stay_separate(self):
        for other in ('const int g2_outlineCandidate[]=int[](2,1);\n',
                      'const uint g2_outlineCandidate[]=int[](1,2);\n'):
            source = 'const int g1_outlineCandidate[]=int[](1,2);\n' + other
            self.assertEqual(share_identical_carrier_tables(source), source)

    def test_compaction_preserves_shader_expressions(self):
        groups = ['uvec4(0u,0u,0u,0u)'] * 1057
        groups[0] = 'uvec4(1u << 2,0u,0u,0u)'
        source = ('const uvec4 outlineDirectory[]=uvec4[](' + ','.join(groups) + ');\n'
                  'uint directory=outlineDirectory[key/4][key%4];')
        self.assertEqual(compact_outline_directory(source), source)

    def test_single_model_is_unchanged(self):
        source = 'const vec3 g1_outlineNormals[]=vec3[](vec3(1));\n'
        self.assertEqual(share_identical_carrier_tables(source), source)


if __name__ == '__main__':
    unittest.main()
