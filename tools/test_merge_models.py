import os
import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from chunk_tables import chunk_tables
from merge_models import merge_models


def model(number, limit, parents, cubes, body=None):
    """One model's declarations, as the bundle writes them."""
    body = body or f'''
    if(id<0 || id>={limit})return -1;
    g{number}_last=id*3;
    return g{number}_parents[id&1]+g{number}_last;
'''
    return f'''int g{number}_parents[]=int[]({",".join(map(str, parents))});
vec4 g{number}_cubes[]= vec4[]({",".join(f"vec4({value}.0)" for value in cubes)});
int g{number}_last=-1;
int g{number}_find(int id){{{body}}}
'''


HEAD = '#version 330\nint nativeGeometry=0;\nint shared_steps[]=int[](1,2,3);\n'
TAIL = '''int findAt(int id){
if(nativeGeometry==1)return g1_find(id);
if(nativeGeometry==2)return g2_find(id);
if(nativeGeometry==3)return g3_find(id);
return -1;}
vec4 cubesAt(int i){
if(nativeGeometry==1)return g1_cubes[i];
if(nativeGeometry==2)return g2_cubes[i];
if(nativeGeometry==3)return g3_cubes[i];
return vec4(0);}
void main(){gl_Position=cubesAt(findAt(gl_VertexID))+vec4(shared_steps[0]);}
'''
OTHER = '\n    return id>4?g3_parents[0]:g3_parents[1];\n'
SOURCE = (HEAD + model(1, 8, [0, 1], [1, 2]) + model(2, 12, [5, 6, 7], [3])
          + model(3, 8, [0, 1], [4, 5, 6], OTHER) + TAIL)


class MergeModelsTest(unittest.TestCase):
    def test_models_that_differ_in_numbers_share_one_function(self):
        result = merge_models(SOURCE, 'vsh')
        self.assertIsNone(re.search(r'\bg\d+_', result))
        # Models 1 and 2 are one function; the limit that differs is read per model.
        self.assertEqual(result.count('int wm_find_1(int id){'), 1)
        self.assertIn('const int wmN0[]=int[](8,8,12,8);', result)
        self.assertIn('if(id<0 || id>=wmN0[nativeGeometry])return -1;', result)
        self.assertIn('wm_last=id*3;', result)
        self.assertEqual(result.count('int wm_last=-1;'), 1)
        # Model 3 has other code: it keeps its own function, and a function picks between them.
        self.assertIn('int wm_find_3(int id){\n    return id>4?wm_parents[0]:wm_parents[1];\n}', result)
        self.assertIn('int wm_find(int id){\nif((nativeGeometry>=1&&nativeGeometry<=2))return wm_find_1(id);\n'
                      'if(nativeGeometry==3)return wm_find_3(id);\nreturn int(0);}', result)

    def test_tables_are_joined_and_equal_tables_stored_once(self):
        result = merge_models(SOURCE, 'vsh')
        # Models 1 and 3 have the same parents: one copy, both at offset 0.
        self.assertIn('int wm_parents[]=int[](0,1,5,6,7);', result)
        self.assertIn('const int wm_parents_o[]=int[](0,0,2,0);', result)
        self.assertIn('return wm_parents[wm_parents_o[nativeGeometry]+int(id&1)]+wm_last;', result)
        self.assertIn('vec4 wm_cubes[]=vec4[](vec4(1.0),vec4(2.0),vec4(3.0),vec4(4.0),vec4(5.0),vec4(6.0));', result)
        self.assertIn('const int wm_cubes_o[]=int[](0,0,2,3);', result)

    def test_chains_become_one_statement(self):
        result = merge_models(SOURCE, 'vsh')
        self.assertIn('int findAt(int id){\nif((nativeGeometry>=1&&nativeGeometry<=3))return wm_find(id);\nreturn -1;}', result)
        self.assertIn('vec4 cubesAt(int i){\nif((nativeGeometry>=1&&nativeGeometry<=3))'
                      'return wm_cubes[wm_cubes_o[nativeGeometry]+int(i)];\nreturn vec4(0);}', result)
        # Declarations that belong to no model stay where they were.
        self.assertIn('int shared_steps[]=int[](1,2,3);', result)

    def test_a_switch_over_the_model_is_merged_too(self):
        switch = ('int findAt(int id){switch(nativeGeometry){case 1:return g1_find(id);case 2:return g2_find(id);'
                  'case 3:return g3_find(id);default:return -1;}}\n')
        source = SOURCE.replace(TAIL[:TAIL.index('vec4 cubesAt')], switch)
        result = merge_models(source, 'vsh')
        self.assertIn('int findAt(int id){{if((nativeGeometry>=1&&nativeGeometry<=3))return wm_find(id);return -1;}}', result)

    def test_a_switch_case_may_be_a_block_that_returns(self):
        switch = ('int findAt(int id){switch(nativeGeometry){case 1:{int v=g1_find(id);return v;}'
                  'case 2:{int v=g2_find(id);return v;}case 3:{int v=g3_find(id);return v;}default:return -1;}}\n')
        source = SOURCE.replace(TAIL[:TAIL.index('vec4 cubesAt')], switch)
        result = merge_models(source, 'vsh')
        self.assertIn('if((nativeGeometry>=1&&nativeGeometry<=3)){int v=wm_find(id);return v;}return -1;', result)
        # A block that falls through to the next case is left as it is.
        open_case = source.replace('{int v=g2_find(id);return v;}', '{g2_last=0;}')
        self.assertEqual(merge_models(open_case, 'vsh'), open_case)


    def test_models_that_are_not_consecutive_use_a_set(self):
        source = SOURCE.replace('g3_', 'g5_').replace('nativeGeometry==3', 'nativeGeometry==5')
        result = merge_models(source, 'vsh')
        self.assertIn('const int wmSet0[]=int[](0,1,1,0,0,1);', result)
        self.assertIn('if((nativeGeometry>=0&&nativeGeometry<=5&&wmSet0[nativeGeometry]!=0))return wm_find(id);', result)

    def test_numbers_that_must_be_constant_keep_models_apart(self):
        def sized(number, size):
            return model(number, 8, [0, 1], [1], f'\n    int seen[{size}];seen[0]=id;\n    switch(id){{case {size}:return 1;}}\n'
                                                 f'    return seen[0]+g{number}_parents[0];\n')
        source = HEAD + sized(1, 2) + sized(2, 3) + TAIL.replace('if(nativeGeometry==3)return g3_find(id);\n', '').replace(
            'if(nativeGeometry==3)return g3_cubes[i];\n', '')
        result = merge_models(source, 'vsh')
        self.assertIn('int seen[2];', result)
        self.assertIn('int seen[3];', result)
        self.assertIn('case 3:return 1;', result)
        self.assertNotIn('wmN', result)

    def test_a_table_with_two_types_is_one_family_per_type(self):
        source = (HEAD + 'vec2 g1_uv[]=vec2[](vec2(1.0));\nvec2 g1_at(int i){return g1_uv[i];}\n'
                  + 'vec3 g2_uv[]=vec3[](vec3(2.0));\nvec2 g2_at(int i){return g2_uv[i].xy;}\n'
                  + 'vec2 at(int i){\nif(nativeGeometry==1)return g1_at(i);\nif(nativeGeometry==2)return g2_at(i);\nreturn vec2(0);}\n')
        result = merge_models(source, 'vsh')
        self.assertIn('vec2 wm_uv_vec2[]=vec2[](vec2(1.0));', result)
        self.assertIn('vec3 wm_uv_vec3[]=vec3[](vec3(2.0));', result)
        self.assertIn('return wm_uv_vec3[i].xy;', result)

    def test_other_sources_are_left_alone(self):
        self.assertEqual(merge_models(SOURCE, 'fsh'), SOURCE)
        with mock.patch.dict(os.environ, {'WSEE_MERGE_MODELS': '0'}):
            self.assertEqual(merge_models(SOURCE, 'vsh'), SOURCE)
        one_model = HEAD + model(1, 8, [0, 1], [1]) + 'void main(){gl_Position=g1_cubes[0];}\n'
        self.assertEqual(merge_models(one_model, 'vsh'), one_model)
        # A model named where no chain has chosen it cannot be rewritten.
        outside = SOURCE.replace('void main(){', 'void main(){g2_last=0;')
        self.assertEqual(merge_models(outside, 'vsh'), outside)
        # A table used whole, not read by index.
        whole = SOURCE.replace('return g1_parents[id&1]+g1_last;', 'return g1_parents.length()+g1_last;')
        self.assertEqual(merge_models(whole, 'vsh'), whole)

    def test_merged_tables_are_chunked_afterwards(self):
        big = HEAD + model(1, 8, [0, 1], range(200)) + model(2, 12, [5, 6, 7], range(200)) + TAIL.replace(
            'if(nativeGeometry==3)return g3_find(id);\n', '').replace('if(nativeGeometry==3)return g3_cubes[i];\n', '')
        result = chunk_tables(merge_models(big, 'vsh'), 'vsh')
        # Equal tables are stored once: 200 vec4, under the 4 KB (256 vec4) limit of a vertex table.
        self.assertIn('vec4 wm_cubes[]=vec4[](', result)
        different = big.replace('vec4 g2_cubes[]= vec4[](vec4(0.0)', 'vec4 g2_cubes[]= vec4[](vec4(9.0)')
        result = chunk_tables(merge_models(different, 'vsh'), 'vsh')
        self.assertEqual(result.count('vec4 wm_cubes_c'), 2)  # 400 vec4: 256 + 144
        self.assertIn('return wm_cubes_at(uint(wm_cubes_o[nativeGeometry]+int(i)));', result)

    @unittest.skipUnless(shutil.which('glslangValidator'), 'glslangValidator is not installed')
    def test_the_result_compiles(self):
        with tempfile.TemporaryDirectory() as directory:
            for name, text in (('before', SOURCE), ('after', chunk_tables(merge_models(SOURCE, 'vsh'), 'vsh'))):
                shader = Path(directory, f'{name}.vert')
                shader.write_text(text)
                compiled = subprocess.run(['glslangValidator', str(shader)], capture_output=True, text=True)
                self.assertEqual(compiled.returncode, 0, compiled.stdout)


if __name__ == '__main__':
    unittest.main()
