import os
import unittest
from unittest import mock

from chunk_tables import chunk_tables


def table(name, count, kind='uvec4'):
    one = {'uvec4': 'uvec4({0}u,1u,2u,3u)', 'int': '{0}', 'vec3': 'vec3({0}.0,0.5,1.0)'}[kind]
    return f'{kind} {name}[]={kind}[](' + ','.join(one.format(i) for i in range(count)) + ');'


class ChunkTablesTest(unittest.TestCase):
    def test_fragment_tables_are_cut_to_256_bytes(self):
        source = table('colors', 40) + '\nvec4 f(uint w){return vec4(colors[w>>2u][w&3u]);}\n'
        result = chunk_tables(source, 'fsh')
        self.assertNotIn('colors[]', result)
        self.assertEqual(result.count('colors_c'), 6)  # three declarations, three cases
        self.assertIn('uvec4 colors_at(uint i){switch(i>>4u){case 0u:return colors_c0[i&15u];', result)
        self.assertIn('return vec4(colors_at(uint(w>>2u))[w&3u]);', result)
        # No piece holds more than 16 uvec4 (256 bytes).
        for line in result.splitlines():
            if line.startswith('uvec4 colors_c'):
                self.assertLessEqual(line.count('uvec4(') - 1, 16)
        # Elements keep their order: element 17 is the second of the second piece.
        self.assertIn('uvec4 colors_c1[]=uvec4[](uvec4(16u,1u,2u,3u),uvec4(17u,1u,2u,3u)', result)

    def test_vertex_tables_keep_four_kilobytes(self):
        source = table('cubes', 300) + '\nuvec4 g(int i){return cubes[i];}\n'
        self.assertEqual(chunk_tables(source, 'vsh').count('uvec4 cubes_c'), 2)  # 256 + 44
        small = table('cubes', 256) + '\nuvec4 g(int i){return cubes[i];}\n'
        self.assertEqual(chunk_tables(small, 'vsh'), small)

    def test_element_size_sets_the_piece_length(self):
        source = table('ids', 100, 'int') + '\nint g(int i){return ids[i];}\n'
        result = chunk_tables(source, 'fsh')
        self.assertIn('int ids_at(uint i){switch(i>>6u){', result)  # 64 ints = 256 bytes
        vectors = table('pivots', 30, 'vec3') + '\nvec3 g(int i){return pivots[i];}\n'
        self.assertIn('switch(i>>4u)', chunk_tables(vectors, 'fsh'))  # 16 vec3 = 192 bytes

    def test_nested_index_expressions(self):
        source = table('a', 40) + '\n' + table('b', 40) + '\nuint f(uint i){return a[b[i>>2u][i&3u]>>2u][(i+1u)&3u];}\n'
        self.assertIn('return a_at(uint(b_at(uint(i>>2u))[i&3u]>>2u))[(i+1u)&3u];', chunk_tables(source, 'fsh'))

    def test_tables_that_are_written_or_passed_whole_stay(self):
        written = table('scratch', 40) + '\nvoid f(){scratch[1]=uvec4(0u);}\n'
        self.assertEqual(chunk_tables(written, 'fsh'), written)
        component = table('scratch', 40) + '\nvoid f(){scratch[1].x+=1u;}\n'
        self.assertEqual(chunk_tables(component, 'fsh'), component)
        whole = table('scratch', 40) + '\nuint g(uvec4 t[40]);\nuint f(){return g(scratch);}\n'
        self.assertEqual(chunk_tables(whole, 'fsh'), whole)
        constant = 'const ' + table('fixed', 40) + '\nuvec4 f(int i){return fixed[i];}\n'
        self.assertEqual(chunk_tables(constant, 'fsh'), constant)

    def test_override_and_idempotence(self):
        source = table('colors', 40) + '\nuvec4 f(int i){return colors[i];}\n'
        with mock.patch.dict(os.environ, {'WSEE_TABLE_CHUNK_BYTES': '0,0'}):
            self.assertEqual(chunk_tables(source, 'fsh'), source)
        once = chunk_tables(source, 'fsh')
        self.assertEqual(chunk_tables(once, 'fsh'), once)


if __name__ == '__main__':
    unittest.main()
