import unittest

import numpy as np

import face_carrier
from face_carrier import EMPTY, FACES_PER_COPY, ORDER
from outline_carrier import fragment_uv


def cube(element, low, size, uv_size=(4, 4)):
    """24 descriptors of one cube; a zero size on an axis makes a flat plane."""
    faces = fragment_uv([dict(face=f, vertex=v, localVertex=[0, 0, 0], visualPixelUV=[0, 0])
                         for f in ORDER for v in range(4)])[1]
    out = []
    for name in ORDER:
        for vertex, bits in enumerate(faces[name]):
            point = [low[i] + bits[i] * size[i] for i in range(3)]
            uv = [element * 10 + (vertex in (1, 2)) * uv_size[0], (vertex >= 2) * uv_size[1]]
            out.append(dict(face=name, vertex=vertex, localVertex=point, visualPixelUV=uv, element=element))
    return out, faces


class FaceCarrierTest(unittest.TestCase):
    def setUp(self):
        solid, self.faces = cube(0, (0, 0, 0), (2, 2, 2))
        plane, _ = cube(1, (0, 0, 0), (4, 0, 4))  # flat: only up and down have area
        self.descriptors = solid + plane

    def test_flat_sides_and_untextured_faces_are_dropped(self):
        visible = face_carrier.model_faces(self.descriptors, self.faces)
        self.assertEqual(len(visible), 6 + 2)
        self.assertEqual({(f[1], f[2]) for f in visible if f[1] == 1}, {(1, 'down'), (1, 'up')})
        # Largest first: the plane's faces (16) before the cube's (4).
        self.assertEqual([f[1] for f in visible[:2]], [1, 1])

    def test_every_visible_face_is_drawn_once_with_its_winding(self):
        visible = face_carrier.model_faces(self.descriptors, self.faces)
        copies, table = face_carrier.face_table(visible, self.faces)
        self.assertEqual(copies, 1)
        self.assertEqual(table.shape, (copies * 72, 6))
        used = table[table != EMPTY]
        self.assertEqual(len(used), len(visible) * 4)
        self.assertEqual(len(set(used.tolist())), len(used))
        for slot, (_, model_cube, model_face, _) in enumerate(visible):
            carrier_cube, carrier_face = divmod(slot, 6)
            ring = []
            for k, bits in enumerate(self.faces[ORDER[carrier_face]]):
                vertex = int(table[carrier_cube * 8 + bits[0] + 2 * bits[1] + 4 * bits[2], carrier_face])
                d = self.descriptors[vertex]
                self.assertEqual((vertex // 24, d['face']), (model_cube, model_face))
                ring.append(np.array(d['localVertex'], dtype=float))
            # The carrier's corner order is counter-clockwise from outside; so is the model's.
            normal = np.cross(ring[1] - ring[0], ring[2] - ring[1])
            outward = {'down': (0, -1, 0), 'up': (0, 1, 0), 'west': (-1, 0, 0),
                       'east': (1, 0, 0), 'north': (0, 0, -1), 'south': (0, 0, 1)}[model_face]
            self.assertGreater(float(np.dot(normal, outward)), 0)

    def test_opposite_sides_share_a_carrier_face(self):
        visible = face_carrier.model_faces(self.descriptors, self.faces)
        paired = face_carrier.pair_faces(visible)
        drawn = []
        for area, cube, name, corners, both in paired:
            face = min(corners.values()) // 4
            drawn.append(face)
            if both:
                self.assertEqual(face % 2, 0)
                drawn.append(face ^ 1)
        self.assertEqual(sorted(drawn), sorted(min(f[3].values()) // 4 for f in visible))
        self.assertEqual([f[0] for f in paired], sorted((f[0] for f in paired), reverse=True))
        _, table = face_carrier.face_table(paired, self.faces)
        marked = {int(v) & 0x7FFF for v in table.reshape(-1) if v != EMPTY and v & face_carrier.PAIRED}
        self.assertEqual({v // 4 for v in marked}, {min(f[3].values()) // 4 for f in paired if f[4]})

    def test_the_shader_reaches_the_opposite_corner(self):
        # mapCorners in the shaders; the vertex pass uses face ^ 1 and k ^ 1 or 3 - k.
        corners = [(4, 0, 1, 5), (2, 6, 7, 3), (3, 1, 0, 2), (6, 4, 5, 7), (2, 0, 4, 6), (7, 5, 1, 3)]
        for face in range(6):
            axis = 2 if face < 2 else 4 if face < 4 else 1
            for k in range(4):
                other = k ^ 1 if face < 2 else 3 - k
                self.assertEqual(corners[face ^ 1][other], corners[face][k] ^ axis)
                self.assertEqual(corners[face][k] & axis, axis if face % 2 else 0)

    def test_detail_levels_keep_the_largest_faces(self):
        faces = [(float(area), 0, 'up', {}) for area in [100] * FACES_PER_COPY + [1] * FACES_PER_COPY]
        self.assertEqual(face_carrier.detail_levels(faces, (0.97, 0.90)), [1])

    def test_lookup_shader_packs_two_vertices_per_word(self):
        table = np.full((72, 6), EMPTY)
        table[0, 0], table[0, 1] = 5, 7
        code = face_carrier.face_lookup_shader(table, 72)
        self.assertIn('uvec4(458757u,', code)  # 5 | 7 << 16
        self.assertIn('int outlinePackedFaceVertex(int identity,int face)', code)

    def test_fully_transparent_faces_are_dropped(self):
        alpha = np.zeros((16, 32), dtype=bool)
        # Cube 0 maps to x in [0, 4], y in [0, 4]; make it fully opaque.
        alpha[0:5, 0:5] = True
        # Cube 1 maps to x in [10, 14], y in [0, 4]; leave it fully transparent.
        visible = face_carrier.model_faces(self.descriptors, self.faces, texture_alpha=alpha)
        self.assertEqual(len(visible), 6)
        self.assertTrue(all(f[1] == 0 for f in visible))


if __name__ == '__main__':
    unittest.main()
