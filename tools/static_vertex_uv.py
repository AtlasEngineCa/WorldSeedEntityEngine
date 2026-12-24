"""Lossless static UV transport for the native entity shader.

Common pixel-aligned atlases fit UV and face ID in one uint per vertex. Avoid
both a large float constant array and the dependent UV-index lookup in that
case. Arbitrary fractional/negative UVs retain the existing float table.
"""
import math


def uint_table(name, values):
    words = list(values)
    words += [0] * (-len(words) % 4)
    return (f'const uvec4 {name}[]=uvec4[](' + ','.join(
        'uvec4(' + ','.join(f'{v}u' for v in words[i:i + 4]) + ')'
        for i in range(0, len(words), 4)) + ');\n')


def pack_uv(rows):
    """Return exact uint words, bit widths and binary scales, or None.

    Match the old shader's ten-decimal literals before testing representability.
    No tolerance or approximate rounding is allowed when selecting this path.
    """
    values = [tuple(float(f'{float(v):.10f}') for v in row) for row in rows]
    if not values or any(len(row) != 3 for row in values):
        raise ValueError('Expected nonempty UV/face triples')
    if any(not math.isfinite(v) or v < 0 for row in values for v in row):
        return None
    if any(row[2] != int(row[2]) or row[2] > 5 for row in values):
        raise ValueError('Expected face IDs from zero to five')
    scales = []
    columns = []
    for axis in range(2):
        for fraction_bits in range(17):
            scale = 1 << fraction_bits
            scaled = [row[axis] * scale for row in values]
            if all(v.is_integer() for v in scaled):
                columns.append([int(v) for v in scaled])
                scales.append(scale)
                break
        else:
            return None
    # GLSL float(uint) is exact throughout this range. Larger integers can
    # round differently from parsed float literals on different drivers.
    if any(max(column) > (1 << 24) for column in columns):
        return None
    columns.append([int(row[2]) for row in values])
    bits = [max(1, max(column).bit_length()) for column in columns]
    if sum(bits) > 32:
        return None
    words = [u | (v << bits[0]) | (face << sum(bits[:2]))
             for u, v, face in zip(*columns)]
    return words, bits, scales


def vertex_uv_shader(rows):
    rows = [tuple(row) for row in rows]
    packed = pack_uv(rows)
    if packed is not None:
        words, bits, scales = packed
        return uint_table('mapPackedUV', words) + (
            'vec3 mapVertexUV(int vertex){uint v=mapPackedUV[vertex/4][vertex%4];'
            f'return vec3(float(v&{(1 << bits[0]) - 1}u)/{float(scales[0])},'
            f'float((v>>{bits[0]}u)&{(1 << bits[1]) - 1}u)/{float(scales[1])},'
            f'float(v>>{sum(bits[:2])}u));}}\n'), 'packed-direct'

    lookup = {}; unique = []; indices = []
    for row in rows:
        if row not in lookup:
            lookup[row] = len(unique)
            unique.append(row)
        indices.append(lookup[row])
    bits = 8 if len(unique) <= 256 else 16 if len(unique) <= 65536 else 32
    per_word = 32 // bits
    words = [sum(index << (bits * i) for i, index in enumerate(indices[at:at + per_word]))
             for at in range(0, len(indices), per_word)]
    code = 'const vec3 mapFloatUV[]=vec3[](' + ','.join(
        'vec3(' + ','.join(f'{float(v):.10f}' for v in row) + ')'
        for row in unique) + ');\n'
    code += uint_table('mapFloatUVIndices', words)
    code += (f'vec3 mapVertexUV(int vertex){{int word=vertex/{per_word};'
             'uint uvWord=mapFloatUVIndices[word/4][word%4];'
             f'return mapFloatUV[int((uvWord>>uint((vertex%{per_word})*{bits}))&{(1 << bits) - 1}u)];}}\n')
    return code, 'float-indexed'
