"""Pack a model's visible faces, not whole cubes, into the copper-golem statue carrier.

The client rebuilds every carrier vertex on its render thread each frame, so a vertex that
draws nothing still costs frame time. Whole-cube packing spends 24 carrier vertices on every
cube, including the zero-area faces of flat planes (a plane is a cube with four empty sides):
28% of the faces of one large model. Face packing gives each visible face one carrier face, largest
first, so a lower level of detail is again a carrier with fewer statue copies.

Each carrier vertex is identified by its statue corner and its face (from its normal), and a
table maps that pair to the model vertex.

At most three sides of a box can face the camera, never two opposite ones. So two opposite
sides of a cube share one carrier face: the entity shader draws the side that faces the
camera (see ``pair_faces``). It used to discard the other one, so the picture is the same with
half the vertices.

The outline (glow) pass has no normals and can
only identify corners, so glowing models switch to a second, cube-packed carrier stored in the
copies after the face-packed ones.
"""
from __future__ import annotations

import numpy as np

# Face order of the carrier's (corner, face) table; matches the entity pass's face index.
ORDER = ['down', 'up', 'west', 'north', 'east', 'south']
CUBES_PER_COPY = 9
FACES_PER_COPY = CUBES_PER_COPY * 6
EMPTY = 0xFFFF
# Set on a table entry whose carrier face also stands for the opposite side of the cube.
PAIRED = 0x8000
AXES = {'down': 'y', 'up': 'y', 'north': 'z', 'south': 'z', 'west': 'x', 'east': 'x'}


def _bits(corner):
    x, y, z = corner
    return x + 2 * y + 4 * z


def _face_uv_bounds(uv, height, width):
    x0 = max(0, int(np.floor(uv[:, 0].min())))
    x1 = min(width, int(np.ceil(uv[:, 0].max())))
    y0 = max(0, int(np.floor(uv[:, 1].min())))
    y1 = min(height, int(np.ceil(uv[:, 1].max())))
    return y0, max(y0 + 1, y1), x0, max(x0 + 1, x1)


def model_faces(descriptors, faces, texture_alpha=None):
    """Visible faces as (area, cube, face name, {corner bits: descriptor index}), largest first.

    A face is dropped when its texture region or its geometry has no area, or when every texel
    in its texture region has alpha == 0: the entity shader already discards such faces, so they
    only cost carrier vertices.
    """
    if len(descriptors) % 24:
        raise ValueError('Descriptors are not whole cubes')
    tex_h, tex_w = texture_alpha.shape[:2] if texture_alpha is not None else (0, 0)
    result = []
    for start in range(0, len(descriptors), 24):
        cube = start // 24
        for name in ORDER:
            entries = sorted(((i, d) for i, d in enumerate(descriptors[start:start + 24], start) if d['face'] == name),
                             key=lambda e: e[1]['vertex'])
            if len(entries) != 4:
                raise ValueError('A cube face does not have four vertices')
            uv = np.array([d['visualPixelUV'] for _, d in entries], dtype=float)
            points = np.array([d['localVertex'] for _, d in entries], dtype=float)
            a, b = uv[2] - uv[0], uv[3] - uv[1]
            uv_area = abs(a[0] * b[1] - a[1] * b[0]) / 2
            area = float(np.linalg.norm(np.cross(points[2] - points[0], points[3] - points[1]))) / 2
            if uv_area <= 1e-9 or area <= 1e-12:
                continue
            if texture_alpha is not None:
                y0, y1, x0, x1 = _face_uv_bounds(uv, tex_h, tex_w)
                if not texture_alpha[y0:y1, x0:x1].any():
                    continue
            corners = {_bits(faces[name][d['vertex']]): index for index, d in entries}
            result.append((area, cube, name, corners))
    result.sort(key=lambda f: (-f[0], f[1], ORDER.index(f[2])))
    return result


def pair_faces(visible):
    """Merges opposite sides of a cube: (area, cube, face name, corners, paired), largest first.

    A pair is listed under its even face; the shader finds the other one as model face ``^ 1``.
    """
    sides = {}
    for area, cube, name, corners in visible:
        sides.setdefault((cube, AXES[name]), []).append((area, cube, name, corners))
    result = []
    for group in sides.values():
        group.sort(key=lambda f: min(f[3].values()))
        faces = [min(f[3].values()) // 4 for f in group]
        if len(group) == 2 and faces[0] % 2 == 0 and faces[1] == faces[0] + 1 and faces[1] * 4 + 4 <= PAIRED:
            result.append((group[0][0] + group[1][0], *group[0][1:], True))
        else:
            result += [(*face, False) for face in group]
    result.sort(key=lambda f: (-f[0], f[1], ORDER.index(f[2])))
    return result


def face_table(visible, faces):
    """Model vertex for every (statue corner, face) of the face-packed copies; EMPTY if unused.

    Carrier face slot s is cube s // 6 of the copies, face ORDER[s % 6]. The k-th corner of the
    carrier face (in the faces table's order, counter-clockwise from outside) takes the model
    face's k-th corner, so every triangle keeps its winding.
    """
    visible = [(*f, False) if len(f) == 4 else f for f in visible]
    copies = -(-len(visible) // FACES_PER_COPY)
    table = np.full((copies * CUBES_PER_COPY * 8, 6), EMPTY, dtype=np.int64)
    for slot, (_, _, name, corners, paired) in enumerate(visible):
        carrier_cube, carrier_face = divmod(slot, 6)
        carrier_name = ORDER[carrier_face]
        for k in range(4):
            identity = carrier_cube * 8 + _bits(faces[carrier_name][k])
            table[identity, carrier_face] = corners[_bits(faces[name][k])] | (PAIRED if paired else 0)
    return copies, table


def detail_levels(visible, coverage=(0.97, 0.90, 0.70)):
    """Face-packed copies per level of detail, most detailed first; only levels that save a copy."""
    total = sum(f[0] for f in visible) or 1.0
    full = -(-len(visible) // FACES_PER_COPY)
    levels = []
    for share in coverage:
        covered, copies = 0.0, full
        for count, face in enumerate(visible, 1):
            covered += face[0]
            if covered / total >= share:
                copies = -(-count // FACES_PER_COPY)
                break
        if copies < (levels[-1] if levels else full):
            levels.append(copies)
    return levels


def face_lookup_shader(table, face_identities):
    """GLSL for the face-packed part of the (identity, face) -> model vertex lookup."""
    values = [int(v) for v in table.reshape(-1)]
    if any(v != EMPTY and not 0 <= v < EMPTY for v in values):
        raise ValueError('Model vertex index does not fit 16 bits')
    if len(values) % 2:
        values.append(EMPTY)
    words = [values[i] | (values[i + 1] << 16) for i in range(0, len(values), 2)]
    from static_vertex_uv import uint_table
    code = uint_table('outlinePackedFaces', words)
    code += f'''
int outlinePackedFaceVertex(int identity,int face){{
    if(identity<0 || identity>={face_identities})return -1;
    int at=identity*6+face;
    uint value=(outlinePackedFaces[at/8][(at/2)%4]>>uint((at%2)*16))&65535u;
    return value==65535u?-1:int(value);
}}
'''
    return code
