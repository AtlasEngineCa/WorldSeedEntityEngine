import unittest

from outline_vertex_tables import topology_tables, outline_vertex_shader


class OutlineVertexTablesTest(unittest.TestCase):
    def test_repeated_permuted_and_empty_cubes_reconstruct_exactly(self):
        canonical = []; faces = []
        for cube, order in enumerate((list(range(24)), list(range(24)), list(reversed(range(24))), None)):
            canonical.extend([-1 if order is None else cube * 24 + order[c] for c in range(8)])
            faces.extend([[-1 if order is None or (c + f) % 2 else cube * 24 + order[(c * 6 + f) % 24]
                           for f in range(6)] for c in range(8)])
        patterns, indices = topology_tables(canonical, faces)
        self.assertEqual(len(patterns), 3)
        self.assertEqual(indices[0], indices[1])
        for identity in range(len(canonical)):
            cube, corner = divmod(identity, 8)
            pattern = patterns[indices[cube]]
            decode = lambda local: -1 if local == 0 else cube * 24 + local - 1
            self.assertEqual(decode(pattern[corner]), canonical[identity])
            for face in range(6):
                self.assertEqual(decode(pattern[8 + corner * 6 + face]), faces[identity][face])

    def test_single_topology_omits_cube_directory(self):
        code = outline_vertex_shader([-1] * 8, [[-1] * 6] * 8)
        self.assertNotIn('outlineCubeTopology', code)
        self.assertIn('identity>=8', code)

    def test_cross_cube_references_are_rejected(self):
        for bad in (-2, 24):
            with self.assertRaises(ValueError):
                topology_tables([bad] + [-1] * 7, [[-1] * 6] * 8)


if __name__ == '__main__':
    unittest.main()
