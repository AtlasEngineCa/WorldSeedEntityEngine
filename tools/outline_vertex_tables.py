"""Share exact cube-local topology in the native outline carrier.

Store local vertex IDs once per distinct cube topology. This avoids thousands
of dynamic integer constants repeated for every cube. Empty carrier padding and
different face orders remain explicit patterns, not assumptions about ordering.
"""
from static_vertex_uv import uint_table


def topology_tables(canonical, face_vertices):
    canonical = list(map(int, canonical))
    faces = [tuple(map(int, row)) for row in face_vertices]
    if len(canonical) % 8 or len(faces) != len(canonical) or any(len(row) != 6 for row in faces):
        raise ValueError('Expected eight corners per cube and six faces per corner')
    patterns = []; lookup = {}; indices = []
    for cube in range(len(canonical) // 8):
        absolute = canonical[cube * 8:(cube + 1) * 8] + [
            v for row in faces[cube * 8:(cube + 1) * 8] for v in row]
        local = tuple(0 if v == -1 else v - cube * 24 + 1 for v in absolute)
        if any(v < 0 or v > 24 for v in local):
            raise ValueError('Outline topology references a different cube')
        if local not in lookup:
            lookup[local] = len(patterns)
            patterns.append(local)
        indices.append(lookup[local])
    if not patterns:
        raise ValueError('Expected at least one cube')
    return patterns, indices


def outline_vertex_shader(canonical, face_vertices, identity_offset=0, packed_faces=None):
    """Lookups for the cube-packed carrier, whose identities start at ``identity_offset``.

    Identities below the offset belong to a face-packed carrier: ``packed_faces`` is its
    (identity, face) -> model vertex table (see face_carrier.py), and its corners alone
    identify no vertex.
    """
    patterns, indices = topology_tables(canonical, face_vertices)
    values = [v for pattern in patterns for v in pattern]
    # Each topology has 56 entries and each local ID fits in one byte.
    words = [sum(v << (8 * i) for i, v in enumerate(values[at:at + 4]))
             for at in range(0, len(values), 4)]
    code = uint_table('outlineLocalTopology', words)
    if len(patterns) == 1:
        pattern = '0'
    else:
        code += uint_table('outlineCubeTopology', indices)
        pattern = 'int(outlineCubeTopology[cube/4][cube%4])'
    if identity_offset % 8:
        raise ValueError('The identity offset must be a whole number of cubes')
    if packed_faces is not None:
        from face_carrier import face_lookup_shader
        code += face_lookup_shader(packed_faces, identity_offset)
    code += f'''
int outlineLocalVertex(int identity,int offset){{
    identity-={identity_offset};
    if(identity<0 || identity>={len(indices) * 8})return -1;
    int cube=identity/8,pattern={pattern};
    int at=pattern*56+offset,word=at/4;
    uint local=(outlineLocalTopology[word/4][word%4]>>uint((at%4)*8))&255u;
    return local==0u?-1:cube*24+int(local)-1;
}}
int outlineCornerVertex(int identity){{return outlineLocalVertex(identity,identity%8);}}
int outlineFaceVertex(int identity,int face){{
'''+('''    if(identity<'''+str(identity_offset)+''')return outlinePackedFaceVertex(identity,face);
''' if packed_faces is not None else '')+f'''    return outlineLocalVertex(identity,8+(identity%8)*6+face);
}}
'''
    return code
