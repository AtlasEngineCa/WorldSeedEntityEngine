"""Lossless tiled RGBA lookup for runtime-map packs using their sampler for pose data."""
import numpy as np
from PIL import Image


def pack_words(values, bits):
    values = np.asarray(values, dtype=np.uint32).ravel(); count = 32 // bits
    values = np.pad(values, (0, (-len(values)) % count))
    return np.bitwise_or.reduce(values.reshape(-1, count) << (np.arange(count, dtype=np.uint32) * bits), axis=1)


def word_array(name, values):
    values = np.pad(values, (0, (-len(values)) % 4)).reshape(-1, 4)
    return ('const uvec4 ' + name + '[]=uvec4[](' + ','.join(
        'uvec4(' + ','.join(str(int(v)) + 'u' for v in row) + ')' for row in values) + ');\n' +
        f'uint {name}At(int i){{return {name}[i/4][i%4];}}\n')


class TileCapacityError(ValueError):
    """The tile dictionary does not fit the shader's unsigned 16-bit IDs."""


def _indexed_texture(path):
    with Image.open(path) as source:
        image = np.asarray(source.convert('RGBA'))
    height, width = image.shape[:2]
    colors, indices = np.unique(image.reshape(-1, 4), axis=0, return_inverse=True)
    if len(colors) > 65536:
        raise ValueError('Static texture has more than 65536 distinct RGBA colors')
    return colors, indices.reshape(height, width)


def _tile_tables(colors, indices, tile_size):
    if tile_size not in (2, 4):
        raise ValueError('Static texture tile size must be 2 or 4')
    height, width = indices.shape
    padded = np.pad(indices, ((0, -height % tile_size), (0, -width % tile_size)), mode='edge')
    h, w = padded.shape
    tiles = padded.reshape(h // tile_size, tile_size, w // tile_size, tile_size)
    tiles = tiles.transpose(0, 2, 1, 3).reshape(-1, tile_size * tile_size)
    unique, tile_ids = np.unique(tiles, axis=0, return_inverse=True)
    if len(unique) > 65536:
        raise TileCapacityError('Static texture has too many unique tiles')
    bits = 8 if len(colors) <= 256 else 16
    metadata = dict(width=width, height=height, palette_colors=len(colors), unique_tiles=len(unique), index_bits=bits, tile_size=tile_size)
    return (pack_words(tile_ids, 16), pack_words(unique, bits), pack_words(colors, 8)), metadata


def generate(path, tile_size=None):
    """Choose smaller exact tiles only for a material shader-size reduction.

    Keep the four-pixel layout for small savings: extra tile-directory entries
    can cost more than they save at runtime. Explicit sizes support comparisons.
    """
    colors, indices = _indexed_texture(path)
    if tile_size is not None:
        return _color_shader(*_tile_tables(colors, indices, tile_size))

    try:
        baseline = _color_shader(*_tile_tables(colors, indices, 4))
    except TileCapacityError:
        return _color_shader(*_tile_tables(colors, indices, 2))
    try:
        candidate = _color_shader(*_tile_tables(colors, indices, 2))
    except TileCapacityError:
        return baseline
    saved = len(baseline[0]) - len(candidate[0])
    return candidate if saved >= 4096 and len(candidate[0]) < len(baseline[0]) * .9 else baseline


def _color_shader(tables, metadata):
    tile_size = metadata['tile_size']
    width, height, bits = (metadata[k] for k in ('width', 'height', 'index_bits'))
    per_word = 32 // bits; columns = (width + tile_size - 1) // tile_size
    code = ''.join(word_array(name, values) for name, values in zip(('wseeTileIds', 'wseeTileColors', 'wseePalette'), tables))
    code += f'''
vec4 wseeStaticColor(ivec2 pixel){{
    pixel=clamp(pixel,ivec2(0),ivec2({width-1},{height-1}));
    int slot=(pixel.y/{tile_size})*{columns}+pixel.x/{tile_size};
    int tile=int((wseeTileIdsAt(slot/2)>>uint((slot%2)*16))&65535u);
    int entry=tile*{tile_size * tile_size}+(pixel.y%{tile_size})*{tile_size}+pixel.x%{tile_size};
    int color=int((wseeTileColorsAt(entry/{per_word})>>uint((entry%{per_word})*{bits}))&{(1<<bits)-1}u);
    uint rgba=wseePaletteAt(color);
    return vec4(rgba&255u,(rgba>>8u)&255u,(rgba>>16u)&255u,rgba>>24u)/255.0;
}}
'''
    return code, metadata


def generate_outline_mask(path):
    """Exact alpha!=0 predicate for outline passes that never consume texture RGB."""
    with Image.open(path) as source:
        alpha=np.asarray(source.convert('RGBA'))[:,:,3]!=0
    height,width=alpha.shape;alpha=np.pad(alpha,((0,(-height)%4),(0,(-width)%4)),mode='edge')
    h,w=alpha.shape
    tiles=alpha.reshape(h//4,4,w//4,4).transpose(0,2,1,3).reshape(-1,16).astype(np.uint32)
    masks=np.bitwise_or.reduce(tiles<<np.arange(16,dtype=np.uint32),axis=1)
    unique,indices=np.unique(masks,return_inverse=True)
    bits=next(b for b in (1,2,4,8,16) if len(unique)<=1<<b);per_word=32//bits
    code=word_array('wseeAlphaTiles',pack_words(indices,bits))+word_array('wseeAlphaMasks',pack_words(unique,16))
    code+=f'''
vec4 wseeStaticColor(ivec2 pixel){{
    pixel=clamp(pixel,ivec2(0),ivec2({width-1},{height-1}));
    int slot=(pixel.y/4)*{(width+3)//4}+pixel.x/4;
    int tile=int((wseeAlphaTilesAt(slot/{per_word})>>uint((slot%{per_word})*{bits}))&{(1<<bits)-1}u);
    uint mask=(wseeAlphaMasksAt(tile/2)>>uint((tile%2)*16))&65535u;
    float visible=float((mask>>uint((pixel.y%4)*4+pixel.x%4))&1u);
    return vec4(1.0,1.0,1.0,visible);
}}
'''
    return code,dict(width=width,height=height,unique_masks=len(unique),index_bits=bits)
