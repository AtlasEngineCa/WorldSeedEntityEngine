#!/usr/bin/env python3
"""Build an O(1)-shader map-resident GPU resource pack directly from compiled WSEE assets.

Moves static bone hierarchies, cube geometry, per-face UVs, and all fitting lossless textures
into the tail rows of each model's 128x128 Sampler0 map (`static_geometry.bin`), keeping
`entity.vsh` (~32 KB), `rendertype_outline.vsh` (~28 KB), and `rendertype_outline.fsh` (~18 KB)
constant-size regardless of model count (1 to 1,000+ models).

Overflow textures that do not fit in a model's remaining map rows are deduplicated and packed
into a single compact 4-bucket adaptive `uvec4[]` blob in `entity.fsh`, bounded by
`--overflow-budget-kb` so cold shader compilation stays fast (< 4 s) on AMD RADV, Intel ANV,
NVIDIA, and Apple Silicon.
"""
from __future__ import annotations

import argparse
import json
import math
import shutil
import sys
import tempfile
import zipfile
from pathlib import Path
from typing import Any

from PIL import Image

TOOLS = Path(__file__).resolve().parent
if str(TOOLS) not in sys.path:
    sys.path.insert(0, str(TOOLS))

import export_runtime_model as erm
import map_resident_data as mrd
import native_lookahead_shader
import outline_carrier
import particle_shader
import player_emote_shader
from carrier_directory import compact_outline_directory
from map_palette_decoder import shader_palette_decoder
from native_map_layout import NativeMapLayout
from native_orbit_clock_shader import CHORD_MIN
from pose_size import checked_pose_bytes
from chunk_tables import chunk_tables
from private_tables import const_tables
from vanilla_shaders import core_source, finalize, pack_mcmeta

SHADERS = Path('assets/minecraft/shaders/core')
CPU_ITEM_PATH = Path('assets/minecraft/items/magma_cream.json')
LOD_COVERAGE = (0.97, 0.90, 0.70)
CARRIER_VERTICES = 216
# Two opposite sides of a cube can't both face the camera, so they share one carrier face and the
# entity shader draws the one that does: a carrier copy of 9 cubes then holds 18 model cubes. The
# outline pass can't tell a carrier cube's sides apart, so a glowing model shows a second carrier
# with one model cube per carrier cube. Those copies start at the pack's "cubic base".
PAIRED_CUBES_PER_COPY = 18
CUBES_PER_COPY = CARRIER_VERTICES // 24
CARRIER_PIECE_WARN_THRESHOLD = 100000
# Addresses from here on are not map pixels: they read the shader-compiled models' data table.
SHADER_DATA_BASE = mrd.MAP_SIZE
SHADER_DATA_MARK = '// WSEE_SHADER_MODEL_DATA\n'
# Map textures in view past which the client gets as slow as with CPU rendering: it searches a list of them per draw.
CROWD_MAPS = 256
# Table entries (16 digits each) past which the build warns about the first load.
SHADER_DATA_WARN_ENTRIES = 4096

_PALETTE_DATA = json.loads((TOOLS / 'protocol' / 'map_palette.json').read_text())
_PALETTE_IDS: list[int] = _PALETTE_DATA['ids']
_PALETTE_RGBA = _PALETTE_DATA['rgba']
_LEGACY_GID = (
    _PALETTE_IDS.index(50) + (_PALETTE_IDS.index(122) << 7)
    if 50 in _PALETTE_IDS and 122 in _PALETTE_IDS
    else 16384
)

ENTITY_GUARD = (
    '#if defined(PER_FACE_LIGHTING) && defined(ALPHA_CUTOUT) '
    '&& !defined(NO_OVERLAY) && !defined(EMISSIVE) && !defined(DISSOLVE) && !defined(APPLY_TEXTURE_MATRIX) && !defined(OIT)\n'
)


def _detail_levels(chunks: list[list[dict[str, Any]]], cubes_per_copy: int) -> list[list[int]]:
    """Per chunk, the carrier copies at each level of detail (most detailed first).

    A level keeps the largest cubes of the whole model, wherever they are stored, until they
    cover its share of the surface; a chunk with none of them is not drawn. Chunks list their
    cubes largest first. Only levels that save a copy count.
    """
    areas = [[erm._cube_area(chunk[i:i + 24]) for i in range(0, len(chunk), 24)] for chunk in chunks]
    ranked = sorted((area for chunk in areas for area in chunk), reverse=True)
    total = sum(ranked) or 1.0
    shown = [-(-len(chunk) // cubes_per_copy) for chunk in areas]
    levels: list[list[int]] = [[] for _ in chunks]
    for share in LOD_COVERAGE:
        covered, smallest = 0.0, 0.0
        for area in ranked:
            covered += area
            smallest = area
            if covered / total >= share:
                break
        copies = [-(-sum(area >= smallest for area in chunk) // cubes_per_copy) for chunk in areas]
        if sum(copies) < sum(shown):
            shown = copies
            for level, count in zip(levels, copies):
                level.append(count)
    return levels


def _compose_unpadded_atlas(contract: dict[str, Any], assets_root: Path) -> Image.Image:
    """Stack used textures without +1px edge padding so 4x4/16x16 tiles keep power-of-2 alignment."""
    descriptors = contract['descriptors']
    textures = contract['textures']
    used = {d['texture'] for d in descriptors}
    images = {k: Image.open(assets_root / v['path']).convert('RGBA') for k, v in textures.items() if k in used}
    tw = max(im.width for im in images.values())
    th = sum(im.height for im in images.values())
    atlas = Image.new('RGBA', (tw, th), (0, 0, 0, 0))
    origins: dict[str, tuple[int, int]] = {}
    top = 0
    for k, im in images.items():
        atlas.paste(im, (0, top))
        origins[k] = (0, top)
        top += im.height
    for d in descriptors:
        ox, oy = origins[d['texture']]
        d['visualPixelUV'] = [float(d['visualPixelUV'][0]) + ox, float(d['visualPixelUV'][1]) + oy]
    return atlas


def _choose_smooth_band(n_bones: int, shader_model: bool = False, pose_bytes: int = 0) -> tuple[int, int, NativeMapLayout]:
    """Pick smooth, compact (dense_slot_bytes, band_bytes, layout) with zero legacy fallback.

    A slot holds at least one tick of the model's own animations (pose_size.pose_bytes): the
    server rounds a pose that does not fit, which looks jerky.
    """
    glow_rows = ((n_bones * 4 + 127) // 128) * 128
    app_rows = 0 if n_bones <= 18 else (((n_bones * 2 + 6) // 7 + 127) // 128) * 128
    if n_bones <= 28 and pose_bytes <= 512:
        # Shader-compiled small rigs use 5 dense slots (<=4,096 B total) so 4 instances share one map.
        slot_bytes, n_slots = 512, (5 if shader_model else 6)
    elif n_bones <= 48 and pose_bytes <= 768:
        slot_bytes, n_slots = 768, 6
    elif n_bones <= 85 and pose_bytes <= 1152:
        slot_bytes, n_slots = 1152, 6
    else:
        # >85 bones (a flying rig with 104 bones has multi-tick curves of up to ~2,017 B):
        # reserve 6 legacy 2,048 B slots (band=14,208 B, still 1 map) so multi-tick lookahead,
        # interruption bridges, and SHARED_AHEAD stay active without slot-ring pressure.
        slot_bytes = 1408
        n_legacy = 6 if shader_model else 5
        band = ((n_legacy * 2048 + native_lookahead_shader.ROOT_TRACK_BYTES + glow_rows + app_rows + 127) // 128) * 128
        return slot_bytes, band, NativeMapLayout.for_bones(n_bones, band_bytes=band)
    band = ((n_slots * slot_bytes + native_lookahead_shader.ROOT_TRACK_BYTES + glow_rows + app_rows + 127) // 128) * 128
    layout = NativeMapLayout.for_bones(n_bones, band_bytes=band)
    return slot_bytes, band, layout


def _prune_chunk_bones(
    contract: dict[str, Any],
    sub_descs: list[dict[str, Any]],
) -> tuple[dict[str, Any], list[int] | None]:
    """Keep only the ancestor closure of bones referenced by cubes in a multi-map chunk."""
    bones = contract['bones']
    if len(bones) >= 511:
        return dict(contract, descriptors=sub_descs), None
    name_to_idx = {b['name']: i for i, b in enumerate(bones)}
    needed: set[int] = set()
    for d in sub_descs:
        bi = int(d['boneIndex'])
        while bi is not None and bi not in needed:
            needed.add(bi)
            p = bones[bi].get('parent')
            bi = name_to_idx.get(p) if p is not None else None
    ordered = sorted(needed)
    if len(ordered) == len(bones):
        return dict(contract, descriptors=sub_descs), None
    remap = {old: new for new, old in enumerate(ordered)}
    pruned_bones = [bones[old] for old in ordered]
    pruned_descs = [dict(d, boneIndex=remap[int(d['boneIndex'])]) for d in sub_descs]
    return dict(contract, bones=pruned_bones, descriptors=pruned_descs), ordered


def _partition_zero_downscale(
    contract: dict[str, Any],
    atlas: Image.Image,
    band_bytes: int,
) -> list[tuple[bytes, int, list[dict[str, Any]]]]:
    """Partition cubes into K >= 1 map chunks so EVERY chunk holds geometry + 100% full-res lossless texture."""
    descs = contract['descriptors']
    n_cubes = len(descs) // 24
    tw, th = atlas.size
    avail = mrd.MAP_SIZE - band_bytes

    # Fast path: try single map first (covers ~80% of all models).
    gd, _ = mrd.encode_geometry(contract, tw, th)
    if len(gd) <= avail:
        masked = mrd.mask_image_to_used_uvs(atlas, descs)
        pt = mrd.prepare_adaptive_texture(masked, tex_shift=0)
        if mrd.encode_map_texture(pt, avail - len(gd)) is not None:
            blob, _, _ = mrd.build_static_blob(contract, atlas, band_bytes, prepared_texture=pt)
            copies = max(1, math.ceil(len(descs) / CARRIER_VERTICES))
            return [(blob, copies, descs)]

    # Sort cubes by UV 16x16 block locality so neighboring UV cubes share blocks inside each chunk.
    cube_order = []
    for ci in range(n_cubes):
        g = descs[ci * 24:(ci + 1) * 24]
        us = [float(d['visualPixelUV'][0]) for d in g]
        vs = [float(d['visualPixelUV'][1]) for d in g]
        cube_order.append((int(min(vs)) // 16, int(min(us)) // 16, ci))
    cube_order.sort()
    sorted_cis = [ci for _, _, ci in cube_order]

    chunks: list[tuple[bytes, int, list[dict[str, Any]]]] = []
    pos = 0
    while pos < n_cubes:
        lo, hi = pos + 1, n_cubes
        best_mid = pos + 1
        best_result: tuple[bytes, int, list[dict[str, Any]]] | None = None
        while lo <= hi:
            mid = (lo + hi) // 2
            sub_descs: list[dict[str, Any]] = []
            for ci in sorted_cis[pos:mid]:
                sub_descs.extend(descs[ci * 24:(ci + 1) * 24])
            sub_descs = erm._largest_cubes_first(sub_descs)
            sub_contract, global_ids = _prune_chunk_bones(contract, sub_descs)
            gd_s, _ = mrd.encode_geometry(sub_contract, tw, th, global_bone_ids=global_ids)
            if len(gd_s) <= avail:
                masked_s = mrd.mask_image_to_used_uvs(atlas, sub_descs)
                pt_s = mrd.prepare_adaptive_texture(masked_s, tex_shift=0)
                if mrd.encode_map_texture(pt_s, avail - len(gd_s)) is not None:
                    blob_s, _, _ = mrd.build_static_blob(
                        sub_contract, atlas, band_bytes, prepared_texture=pt_s, global_bone_ids=global_ids
                    )
                    copies_s = max(1, math.ceil(len(sub_descs) / CARRIER_VERTICES))
                    best_mid = mid
                    best_result = (blob_s, copies_s, sub_descs)
                    lo = mid + 1
                    continue
            hi = mid - 1
        if best_result is None:
            raise ValueError(
                f"Single cube of model {contract['model_id']} exceeds map capacity ({avail} digits)"
            )
        chunks.append(best_result)
        pos = best_mid
    return chunks


def _digit_decoder_glsl(include_sampler_decl: bool = True, banded: bool = False, shader_data: bool = False) -> str:
    """Fast bitwise map palette decoder + d2/d3 helpers.

    Dynamic map reads stay on ``digit``/``d2``/``d3`` (pure ``Sampler0``), while static geometry
    and texture reads use ``sdigit``/``sd2``/``sd3`` so only static call sites touch
    ``wseeShaderDigit`` when ``shader_data`` is enabled.
    """
    base = shader_palette_decoder(_PALETTE_RGBA).replace('mapTexture', 'Sampler0')
    if not include_sampler_decl:
        base = base.replace('uniform sampler2D Sampler0;\n', '')
    head = 'int digit(int index) {\n'
    if head not in base:
        raise ValueError('Palette decoder has no digit function')
    before, body = '', ''
    if banded:
        before += 'int mapBandBase=0;\n'
        body += '    int px=mapBandBase+index;\n'
        base = base.replace('ivec2(index%128,index/128)', 'ivec2(px&127,px>>7)')
    else:
        base = base.replace('ivec2(index%128,index/128)', 'ivec2(index&127,index>>7)')
    base = base.replace(head, before + head + body)
    base = base.replace('[bucket/4u][bucket%4u]', '[bucket>>2u][bucket&3u]')
    base = base.replace('[slot/4u][slot%4u]', '[slot>>2u][slot&3u]')
    if shader_data:
        static_helpers = (
            'int wseeShaderDigit(int i);\n'
            f'int sdigit(int index){{if(index>={SHADER_DATA_BASE})return wseeShaderDigit(index-{SHADER_DATA_BASE});return digit(index);}}\n'
            'int sd2(int at){return sdigit(at)|(sdigit(at+1)<<7);}\n'
            'int sd3(int at){return sdigit(at)|(sdigit(at+1)<<7)|(sdigit(at+2)<<14);}\n'
        )
    else:
        static_helpers = (
            'int sdigit(int index){return digit(index);}\n'
            'int sd2(int at){return d2(at);}\n'
            'int sd3(int at){return d3(at);}\n'
        )
    return base + '''
int d2(int at){return digit(at)|(digit(at+1)<<7);}
int d3(int at){return digit(at)|(digit(at+1)<<7)|(digit(at+2)<<14);}
''' + static_helpers


_POPCOUNT_AND_FACE_UV = '''
int popcount6(int m){
    m=(m&21)+((m>>1)&21);
    return (m&3)+((m>>2)&3)+((m>>4)&3);
}
bool decodeFaceUVQuad(int geomOff,int cube,int face,out vec2 c0,out vec2 c1,out vec2 c2,out vec2 c3){
    int uvDirOff=geomOff+sd2(geomOff+16);
    int uvDataOff=geomOff+sd2(geomOff+18);
    int dirAt=uvDirOff+cube*3;
    int mask=sdigit(dirAt+2);
    if((mask&(1<<face))==0)return false;
    int baseFace=sd2(dirAt)+popcount6(mask&((1<<face)-1));
    bool compactUv=(sdigit(geomOff+4)&64)!=0;
    int at=uvDataOff+baseFace*(compactUv?5:6);
    uint lo=0u,hi=0u;
    int uvN=(geomOff>=0)?(compactUv?5:6):0;
    for(int k=0;k<uvN;k++){
        uint d=uint(sdigit(at+k));
        if(k<4)lo|=d<<uint(k*7);
        else hi|=d<<uint((k-4)*7);
    }
    float u0,v0,u2,v2;
    bool swap;
    if(compactUv){
        u0=float(lo&511u);
        v0=float((lo>>9u)&511u);
        u2=u0+float(int((lo>>18u)&255u)-128);
        v2=v0+float(int(((lo>>26u)&3u)|((hi&63u)<<2u))-128);
        swap=((hi>>6u)&1u)!=0u;
    } else {
        float uvInv=((sdigit(geomOff+5)&32)!=0)?0.5:1.0;
        u0=float(lo&1023u)*uvInv;
        v0=float((lo>>10u)&1023u)*uvInv;
        u2=float(((lo>>20u)&255u)|((hi&3u)<<8u))*uvInv;
        v2=float((hi>>2u)&1023u)*uvInv;
        swap=((hi>>12u)&1u)!=0u;
    }
    c0=vec2(u0,v0);
    c2=vec2(u2,v2);
    c1=swap?vec2(u2,v0):vec2(u0,v2);
    c3=swap?vec2(u0,v2):vec2(u2,v0);
    return true;
}
'''

_MAP_TEXTURE_DECODER_GLSL = '''
// Single sdigit() call site inside a dynamic-bound loop keeps compile time O(1) when
// shader-compiled models use chunked switch tables.
vec4 wseeMapStaticColor(ivec2 pixel){
    int p0=mapTex0.x,p1=mapTex0.y,p2=mapTex0.z,p3=mapTex0.w;
    int w=p0&4095,h=(p0>>12)&4095,b4=(p0>>24)&127;
    int bpp=b4&15,texShift=(b4>>4)&3;
    bool opaqueOnly=(b4&64)!=0;
    int blockBits=p1&15,tileBits=(p1>>4)&15,bw=(p1>>8)&127,oxBlk=(p1>>15)&127,oyBlk=(p1>>22)&127;
    int cropBh=p2&127;
    int x=clamp(pixel.x>>texShift,0,w-1);
    int y=clamp(pixel.y>>texShift,0,h-1);
    int bx=(x>>4)-oxBlk,by=(y>>4)-oyBlk;
    if(bx<0 || bx>=bw || by<0 || by>=cropBh)return vec4(0.0);
    int tx=(x&15)>>2,ty=(y&15)>>2,pidx=(y&3)*4+(x&3);
    int tdataOff=mapTex1.w,n1=p3&16383,n12=(p3>>14)&16383,n124=mapTex2.x;
    int baseDigit=mapTex1.y,bitIdx=(by*bw+bx)*blockBits,width=blockBits;
    int phase=0,cidxBase=0,tid=0;
    int maxPhase=mapRuntime>0?5:0;
    for(int step=0;step<maxPhase;step++){
        int di=baseDigit+bitIdx/7,off=bitIdx%7;
        int n=(phase==4)?(opaqueOnly?(off>4?5:4):4):(1+int(off+width>7)+int(off+width>14));
        uint raw=0u;
        for(int k=0;k<n;k++)raw|=uint(sdigit(di+k))<<uint(k*7);
        if(phase==4){
            uint word=opaqueOnly?((raw>>uint(off))&16777215u):raw;
            float a=opaqueOnly?1.0:float((word>>24u)&15u)/15.0;
            return vec4(float(word&255u)/255.0,float((word>>8u)&255u)/255.0,float((word>>16u)&255u)/255.0,a);
        }
        int val=int((raw>>uint(off))&uint((1<<width)-1));
        if(phase==0){
            if(val==0)return vec4(0.0);
            baseDigit=mapTex1.z;bitIdx=((val-1)*16+ty*4+tx)*tileBits;width=tileBits;phase=1;
        } else if(phase==1){
            tid=val;baseDigit=tdataOff;
            if(tid<n1){bitIdx=tid*bpp;width=bpp;phase=3;}
            else if(tid<n12){cidxBase=mapTex2.y+(tid-n1)*(2*bpp+16);bitIdx=cidxBase+2*bpp+pidx;width=1;phase=2;}
            else if(tid<n124){cidxBase=mapTex2.z+(tid-n12)*(4*bpp+32);bitIdx=cidxBase+4*bpp+pidx*2;width=2;phase=2;}
            else {bitIdx=mapTex2.w+(tid-n124)*(16*bpp)+pidx*bpp;width=bpp;phase=3;}
        } else if(phase==2){
            bitIdx=cidxBase+val*bpp;width=bpp;phase=3;
        } else {
            if(opaqueOnly && val==0)return vec4(0.0);
            baseDigit=mapTex1.x;bitIdx=opaqueOnly?(val*24):(val*28);width=24;phase=4;
        }
    }
    return vec4(0.0);
}
'''


def _uvec4_table_glsl(name: str, words: list[int]) -> str:
    if not words:
        return ''
    pad = (-len(words)) % 4
    padded = words + [0] * pad
    rows = [
        f'uvec4({padded[i]}u,{padded[i+1]}u,{padded[i+2]}u,{padded[i+3]}u)'
        for i in range(0, len(padded), 4)
    ]
    return f'const uvec4 {name}[]=uvec4[]({",".join(rows)});\n'


def _build_universal_vertex_functions(
    models: list[dict[str, Any]],
    max_copies: int,
    playback_lag: int,
    outline: bool,
    vsh_data_len: int = 0,
    cubic_base: int = 0,
) -> str:
    """Emit the constant-size O(1) universal vertex decoder (entity.vsh or rendertype_outline.vsh)."""
    tags = outline_carrier.carrier(max_copies)
    carrier_code = compact_outline_directory(tags['shader'])
    carrier_code = carrier_code.replace('position.y-=float(copy)*4.0+1.0+offset;', 'position.y=anchorY;')
    normals_code = ''
    if not outline:
        normals_code = (
            'const vec3 outlineNormals[]=vec3[]('
            + ','.join('vec3(' + ','.join(f'{v:.10f}' for v in row) + ')' for row in tags['normal_tags'])
            + ');\n'
        )

    # Compact per-model config table: 1 ivec4 per model ID (indexed by nativeGeometry - 1).
    max_gid = max(m['id'] for m in models)
    by_id = {m['id']: m for m in models}
    cfg_rows = []
    scales = []
    # Shader-compiled models: one row per chunk, ivec3(first carrier copy, vsh geom digit offset, fsh tex digit offset).
    shader_rows: list[str] = []
    has_shader = any(m.get('shader_chunks') for m in models)
    for gid in range(1, max_gid + 1):
        m = by_id.get(gid)
        if m is None:
            cfg_rows.append('ivec4(0)')
            scales.append(1.0)
        else:
            geom_off = m['band_bytes']
            if m.get('shader_chunks'):
                if len(m['shader_chunks']) > 63:
                    raise ValueError(f"{m['model_id']} has too many chunks to compile into the shaders")
                geom_off = -(len(shader_rows) * 64 + len(m['shader_chunks']))
                shader_rows += [f'ivec3({copy},{vsh_off},{fsh_off})' for copy, vsh_off, fsh_off in m['shader_chunks']]
            root_track = m['root_track']
            glow = m['glow_offset']
            app = m['appearance_offset']
            stride = m['dense_slot_bytes']
            ov_base = m['overflow_alpha_base'] if outline else m['overflow_rgb_base']
            cfg_rows.append(
                f'ivec4({geom_off},{root_track},{(glow & 16383) | ((app & 16383) << 14)},{(stride & 2047) | (ov_base << 11)})'
            )
            scales.append(float(m['scale']))

    uniform_scale = len(set(scales)) == 1
    if uniform_scale:
        scale_decl = f'float bundleModelScale(int idx){{return {scales[0]:.12f};}}\n'
    else:
        scale_decl = (
            'const float bundleModelScales[]=float[]('
            + ','.join(f'{s:.12f}' for s in scales)
            + ');\nfloat bundleModelScale(int idx){return bundleModelScales[idx];}\n'
        )

    cfg_table = f'const ivec4 bundleModelCfg[]=ivec4[]({",".join(cfg_rows)});\n' + scale_decl
    if has_shader:
        cfg_table += (f'const ivec3 wseeShaderChunks[]=ivec3[]({",".join(shader_rows)});\n'
                      'int bundleCopyBase=0,bundleTexBase=0;\nfloat outlineAnchorY();\n')
    select_args = 'float localY' if has_shader else ''
    select_call = 'position.y' if has_shader else ''
    # A shader-compiled model reads its chunk from the table: the carrier copy picks the chunk.
    if has_shader:
        select_geom = f'''    if(cfg.x==0)return false;
    if(cfg.x<0){{
        int info=-cfg.x,row=info>>6,count=info&63;
        int copy=int(floor((localY-outlineAnchorY())/4.0));
        ivec3 pick=wseeShaderChunks[row];
        for(int k=1;k<count;k++){{ivec3 c=wseeShaderChunks[row+k];if(copy>=c.x)pick=c;}}
        bundleCopyBase=pick.x;
        bundleGeomOff={SHADER_DATA_BASE}+pick.y;
        bundleTexBase=pick.z;
    }} else {{
        bundleCopyBase=0;
        bundleGeomOff=cfg.x;
        bundleTexBase=0;
    }}
'''
    else:
        select_geom = '    if(cfg.x<=0)return false;\n    bundleGeomOff=cfg.x;\n'
    static_abs = f'(bundleGeomOff>={SHADER_DATA_BASE}?0:mapBandBase)' if has_shader else 'mapBandBase'
    tex_data_base = (
        f'(bundleGeomOff>={SHADER_DATA_BASE}?({SHADER_DATA_BASE + (vsh_data_len if outline else 0)}+bundleTexBase):(mapBandBase+texOff))'
        if has_shader
        else '(mapBandBase+texOff)'
    )
    geom_mask = '4194303' if has_shader else '16383'
    copy_shift = '    position.y-=float(bundleCopyBase)*4.0;\n' if has_shader else ''

    chord_min = CHORD_MIN
    floor_lag = f'{float(playback_lag + 1):.1f}'

    decoder = _digit_decoder_glsl(include_sampler_decl=not outline, banded=True, shader_data=has_shader)
    glow_decl = 'vec3 nativeBoneGlowColor=vec3(1.0);\n' if outline else ''
    outline_vertex_body = (
        '''int outlineVertex(inout vec3 position){
WSEE_COPY_SHIFT    outlineCanonical=outlineIdentity(position,outlineAnchorY());
    if(outlineCanonical<0)return -1;
WSEE_CUBIC    if(!cubic)return -1;
    int cube=outlineCanonical>>3;
    int corner=outlineCanonical&7;
    if(cube>=bundleCubes)return -1;
    for(int f=0;f<6;f++){
        ivec4 mc=mapCorners[f];
        for(int k=0;k<4;k++)if(mc[k]==corner)return cube*24+f*4+k;
    }
    return -1;
}
'''
        if outline
        else '''const int nfToFace[6]=int[](0,1,4,2,5,3);
bool mapPaired=false;
int outlineVertex(inout vec3 position){
WSEE_COPY_SHIFT    outlineCanonical=outlineIdentity(position,outlineAnchorY());
    if(outlineCanonical<0)return -1;
WSEE_CUBIC    mapPaired=!cubic;
    int cube=outlineCanonical>>3;
    int corner=outlineCanonical&7;
    int nf=-1;float best=.95;
    for(int i=0;i<6;i++){float score=dot(normalize(Normal),outlineNormals[i]);if(score>best){best=score;nf=i;}}
    if(nf<0)return -1;
    int f=nfToFace[nf];
    ivec4 mc=mapCorners[f];
    // Carrier sides 0-2 stand for the three pairs of sides of one model cube, 3-5 for the next one's.
    if(mapPaired){cube=cube*2+f/3;f=(f%3)*2;}
    if(cube>=bundleCubes)return -1;
    for(int k=0;k<4;k++)if(mc[k]==corner)return cube*24+f*4+k;
    return -1;
}
'''
    )

    outline_vertex_body = outline_vertex_body.replace('WSEE_COPY_SHIFT', copy_shift)
    # A shader-compiled chunk counts its copies from its own first one, so its base says which carrier it is.
    chunk_cubic = f'bundleCopyBase>={cubic_base}' if has_shader else 'false'
    cubic = (f'    bool cubic={chunk_cubic};\n'
             f'    if(!cubic && outlineCanonical>={cubic_base * 72}){{cubic=true;outlineCanonical-={cubic_base * 72};}}\n')
    outline_vertex_body = outline_vertex_body.replace('WSEE_CUBIC', cubic)

    glow_check = (
        '''    int glowAt=bundleGlow+poseBone*4;
    int glowCode=d3(glowAt)|(digit(glowAt+3)<<21);
    if((glowCode&16777216)==0)return false;
    nativeBoneGlowColor=vec3((glowCode>>16)&255,(glowCode>>8)&255,glowCode&255)/255.0;
'''
        if outline
        else ''
    )

    uv_decode_block = (
        ''
        if outline
        else '''    vec2 uvC0,uvC1,uvC2,uvC3;
    if(!decodeFaceUVQuad(bundleGeomOff,cube,face,uvC0,uvC1,uvC2,uvC3))return false;
    vec2 fuv=fv==0?uvC0:(fv==1?uvC1:(fv==2?uvC2:uvC3));
    vec2 uvLo=min(uvC0,uvC2)+0.0005,uvHi=max(uvC0,uvC2)-0.0005;
    uv=clamp(fuv,uvLo,uvHi);
'''
    )

    normal_init = (
        '''    int a=mapCorners[face][0],b=mapCorners[face][1],c=mapCorners[face][2];
    vec3 pa=edges*vec3(a&1,(a>>1)&1,(a>>2)&1),pb=edges*vec3(b&1,(b>>1)&1,(b>>2)&1),pc=edges*vec3(c&1,(c>>1)&1,(c>>2)&1);
    normal=normalize(cross(pb-pa,pc-pa));
    vec3 faceRef=origin+pa+mapOffsetsAt(bone);
    vec3 opposite=edges*((face<2?vec3(0.0,1.0,0.0):(face<4?vec3(0.0,0.0,1.0):vec3(1.0,0.0,0.0)))*((face&1)==0?1.0:-1.0));
'''
        if not outline
        else ''
    )

    normal_bone = (
        '''        vec3 faceRel=faceRef-pivot;
        if(hasScale){
            faceRel*=scale;opposite*=scale;
            normal*=vec3(scale.y*scale.z,scale.z*scale.x,scale.x*scale.y);
        }
        if(hasRot){
            vec3 ec=cos(rotation*.5),es=sin(rotation*.5);
            vec4 eq=vec4(es.x*ec.y*ec.z-ec.x*es.y*es.z,ec.x*es.y*ec.z+es.x*ec.y*es.z,ec.x*ec.y*es.z-es.x*es.y*ec.z,ec.x*ec.y*ec.z+es.x*es.y*es.z);
            rel=rel+2.0*cross(eq.xyz,cross(eq.xyz,rel)+eq.w*rel);
            faceRel=faceRel+2.0*cross(eq.xyz,cross(eq.xyz,faceRel)+eq.w*faceRel);
            normal=normal+2.0*cross(eq.xyz,cross(eq.xyz,normal)+eq.w*normal);
            opposite=opposite+2.0*cross(eq.xyz,cross(eq.xyz,opposite)+eq.w*opposite);
        }
        faceRef=pivot+localPosition+faceRel;
'''
        if not outline
        else '        if(hasRot)rel=rotateEuler(rotation,rel);\n'
    )

    normal_root = (
        '''    normal*=vec3(-1.0,1.0,-1.0);
    float nLen=length(normal);
    normal=nLen>1e-12?normal/nLen:vec3(0.0,1.0,0.0);
    faceRef*=vec3(-bundleScale,bundleScale,-bundleScale);
    p=mapRotateQuaternion(rootTrackRotation,p*rootTrackScale)+rootTrackTranslation;
    faceRef=mapRotateQuaternion(rootTrackRotation,faceRef*rootTrackScale)+rootTrackTranslation;
    opposite=mapRotateQuaternion(rootTrackRotation,opposite*vec3(-bundleScale,bundleScale,-bundleScale)*rootTrackScale);
    normal=mapRotateQuaternion(rootTrackRotation,normal)*sign(rootTrackScale);
'''
        if not outline
        else '    p=mapRotateQuaternion(rootTrackRotation,p*rootTrackScale)+rootTrackTranslation;\n'
    )

    # A side that faces away is never seen; a paired carrier face then draws the opposite side. The
    # normal stays: the corners now run the other way round, and the fragment shader lights such a
    # quad by the reversed normal.
    backface = '' if outline else (
        '''    if(dot(normal,position+faceRef)>0.0){
        if(!mapPaired || dot(normal,position+faceRef+opposite)<0.0)return false;
        p+=opposite;
        fv=face<2?fv^1:3-fv;face^=1;
    }
''' + uv_decode_block)

    return f'''flat out int mapRuntime;
flat out int mapHit;
flat out int nativeGeometry;
flat out ivec4 mapTex0;
flat out ivec4 mapTex1;
flat out ivec4 mapTex2;
{glow_decl}int mapVertexIndex=-1;
{ENTITY_GUARD}{decoder}
vec3 rotateEuler(vec3 a,vec3 v){{
    vec3 c=cos(a*.5),s=sin(a*.5);
    vec4 q=vec4(s.x*c.y*c.z-c.x*s.y*s.z,c.x*s.y*c.z+s.x*c.y*s.z,c.x*c.y*s.z-s.x*s.y*c.z,c.x*c.y*c.z+s.x*s.y*s.z);
    return v+2.0*cross(q.xyz,cross(q.xyz,v)+q.w*v);
}}
const ivec4 mapCorners[6]=ivec4[](ivec4(4,0,1,5),ivec4(2,6,7,3),ivec4(3,1,0,2),ivec4(6,4,5,7),ivec4(2,0,4,6),ivec4(7,5,1,3));
{cfg_table}
int bundleGeomOff=0,bundleCubes=0,bundleBones=0,bundleDepth=0,bundleAppearance=0,bundleGlow=0,bundleHistoryEnd=0,bundleRootTrack=0,bundleDenseStride=1152;
int bundleCubesOff=0,bundleRotEdgesOff=0;
bool bundleSparseBones=false;
float bundleScale=1.0,bundleCoordScale=1.0;
bool selectNativeGeometry({select_args}){{
    nativeGeometry=d2(2);
    if(nativeGeometry<1 || nativeGeometry>{max_gid})return false;
    ivec4 cfg=bundleModelCfg[nativeGeometry-1];
{select_geom}    bundleRootTrack=cfg.y;
    bundleHistoryEnd=cfg.y;
    bundleGlow=cfg.z&16383;
    bundleAppearance=(cfg.z>>14)&16383;
    bundleDenseStride=cfg.w&2047;
    bundleScale=bundleModelScale(nativeGeometry-1);
    bundleCubes=sd2(bundleGeomOff);
    bundleBones=sd2(bundleGeomOff+2);
    bundleDepth=sdigit(bundleGeomOff+4)&63;
    int gFlags=sdigit(bundleGeomOff+5);
    bundleCoordScale=exp2(-float(gFlags&31));
    bundleSparseBones=(gFlags&64)!=0;
    int texRel=sd2(bundleGeomOff+10);
    if(texRel>0){{
        int texOff=bundleGeomOff+texRel;
        int tw=sd2(texOff),th=sd2(texOff+2);
        int b4=sdigit(texOff+4),b5=sdigit(texOff+5),b6=sdigit(texOff+6),bw=sdigit(texOff+7);
        int bpp=b4&15,blockBits=b5&15,tileBits=b6&15;
        int cropBh=((b5>>4)&7)|(((b6>>4)&7)<<3);
        if(cropBh==0)cropBh=(th+15)>>4;
        int oxBlk=sdigit(texOff+22),oyBlk=sdigit(texOff+23);
        int n1=sd2(texOff+16),n2=sd2(texOff+18),n4=sd2(texOff+20);
        int b1End=n1*bpp;
        int b2End=b1End+n2*(2*bpp+16);
        int b4End=b2End+n4*(4*bpp+32);
        int texDataBase={tex_data_base};
        mapTex0=ivec4((tw&4095)|((th&4095)<<12)|((b4&127)<<24),(blockBits&15)|((tileBits&15)<<4)|((bw&127)<<8)|((oxBlk&127)<<15)|((oyBlk&127)<<22),(cropBh&127)|128|((({static_abs}+bundleGeomOff)&{geom_mask})<<8),(n1&16383)|(((n1+n2)&16383)<<14));
        mapTex1=ivec4(texDataBase+sd2(texOff+8),texDataBase+sd2(texOff+10),texDataBase+sd2(texOff+12),texDataBase+sd2(texOff+14));
        mapTex2=ivec4(n1+n2+n4,b1End,b2End,b4End);
    }} else {{
        mapTex0=ivec4(0,0,(({static_abs}+bundleGeomOff)&{geom_mask})<<8,0);mapTex1=ivec4(0);mapTex2=ivec4(0);
    }}
    bundleCubesOff=bundleGeomOff+sd2(bundleGeomOff+12);
    bundleRotEdgesOff=bundleGeomOff+sd2(bundleGeomOff+14);
    return true;
}}
float mapS14(int at){{return float(sd2(at)-8192)*bundleCoordScale;}}
vec3 mapVec3(int at){{return vec3(mapS14(at),mapS14(at+2),mapS14(at+4));}}
int mapBonePoseIdx(int bone){{return bundleSparseBones?((sd3(bundleGeomOff+20+bone*15)>>9)&511):bone;}}
int mapParentsAt(int bone){{
    if(bundleSparseBones){{int p=sd3(bundleGeomOff+20+bone*15)&511;return p>=511?-1:p;}}
    int p=sd2(bundleGeomOff+20+bone*14);return p>=16383?-1:p;
}}
vec3 mapPivotsAt(int bone){{return mapVec3(bundleGeomOff+20+bone*(bundleSparseBones?15:14)+(bundleSparseBones?3:2));}}
vec3 mapOffsetsAt(int bone){{return mapVec3(bundleGeomOff+20+bone*(bundleSparseBones?15:14)+(bundleSparseBones?9:8));}}
{_POPCOUNT_AND_FACE_UV}
{carrier_code}
{normals_code}
int outlineCanonical=-1;
float outlineAnchorY(){{
    return float(d3(4)-1048576)/512.0-float(CameraBlockPos.y)+CameraOffset.y;
}}
{outline_vertex_body}
float mapValue(int offset){{return float(d3(offset)-1048576)/16384.0;}}
vec3 mapRotateQuaternion(vec4 q,vec3 p){{return p+2.0*cross(q.xyz,cross(q.xyz,p)+q.w*p);}}
vec4 mapSlerp(vec4 a,vec4 b,float t){{
    a=normalize(a);b=normalize(b);float d=dot(a,b);
    if(d<0.0){{b=-b;d=-d;}}
    if(d>0.9995)return normalize(mix(a,b,t));
    float angle=acos(clamp(d,-1.0,1.0));
    return (sin((1.0-t)*angle)*a+sin(t*angle)*b)/sin(angle);
}}
vec4 mapMulQuaternion(vec4 a,vec4 b){{
    return vec4(a.w*b.x+a.x*b.w+a.y*b.z-a.z*b.y,a.w*b.y-a.x*b.z+a.y*b.w+a.z*b.x,
                a.w*b.z+a.x*b.y-a.y*b.x+a.z*b.w,a.w*b.w-a.x*b.x-a.y*b.y-a.z*b.z);
}}
vec3 rootTrackTranslation=vec3(0.0);vec4 rootTrackRotation=vec4(0.0,0.0,0.0,1.0);float rootTrackScale=1.0;
bool mapAnalyticRoot(int whole,float partial){{
    int at=bundleRootTrack+{native_lookahead_shader.ANALYTIC_ROOT_OFFSET};
    if(digit(at)!=1)return false;
    int t0=d3(at+1);
    if(whole<t0)return false;
    int exponent=digit(at+4);
    if(exponent<1)return false;
    float posScale=exp2(float(exponent-1));
    float t=float(whole-t0)+partial;
    vec4 q0=vec4(0.0);vec3 omega=vec3(0.0),c=vec3(0.0),A=vec3(0.0),B=vec3(0.0),w=vec3(0.0);float ratio=1.0;
    int n20=bundleBones>0?20:0;
    for(int j=0;j<n20;j++){{
        float v=mapValue(at+5+j*3);
        if(j<4){{if(j==0)q0.x=v;else if(j==1)q0.y=v;else if(j==2)q0.z=v;else q0.w=v;}}
        else if(j<7){{if(j==4)omega.x=v;else if(j==5)omega.y=v;else omega.z=v;}}
        else if(j==7){{ratio=v;}}
        else if(j<11){{if(j==8)c.x=v;else if(j==9)c.y=v;else c.z=v;}}
        else if(j<14){{if(j==11)A.x=v;else if(j==12)A.y=v;else A.z=v;}}
        else if(j<17){{if(j==14)B.x=v;else if(j==15)B.y=v;else B.z=v;}}
        else {{if(j==17)w.x=v;else if(j==18)w.y=v;else w.z=v;}}
    }}
    omega*=(1.0/64.0);c*=posScale;A*=posScale;B*=posScale;w*=(1.0/64.0);
    vec3 pos;
    pos.x=w.x>0.0?(c.x+A.x*cos(w.x*t)+B.x*sin(w.x*t)):(c.x+(A.x+B.x*t)*t*(1.0/64.0));
    pos.y=w.y>0.0?(c.y+A.y*cos(w.y*t)+B.y*sin(w.y*t)):(c.y+(A.y+B.y*t)*t*(1.0/64.0));
    pos.z=w.z>0.0?(c.z+A.z*cos(w.z*t)+B.z*sin(w.z*t)):(c.z+(A.z+B.z*t)*t*(1.0/64.0));
    float wLen=length(omega);
    vec4 rot=q0;
    if(wLen>1e-7){{
        float halfAng=0.5*wLen*t;
        vec4 dq=vec4(omega*(sin(halfAng)/wLen),cos(halfAng));
        rot=mapMulQuaternion(dq,q0);
    }}
    rootTrackTranslation=pos;rootTrackRotation=rot;rootTrackScale=ratio;
    return true;
}}
bool mapRootKey(int sequence,out vec3 translation,out vec4 rotation,out float ratio){{
    int at=bundleRootTrack+(sequence-{native_lookahead_shader.ROOT_KEYS}*int(floor(float(sequence)/{native_lookahead_shader.ROOT_KEYS}.0)))*{native_lookahead_shader.ROOT_KEY_STRIDE};
    int exponent=digit(at+1);
    if(exponent<1 || digit(at)!=(sequence&127))return false;
    translation=vec3(0.0);rotation=vec4(0.0,0.0,0.0,1.0);ratio=1.0;
    int n8=bundleBones>0?8:0;
    for(int j=0;j<n8;j++){{
        float v=mapValue(at+2+j*3);
        if(j==0)translation.x=v;else if(j==1)translation.y=v;else if(j==2)translation.z=v;
        else if(j==3)rotation.x=v;else if(j==4)rotation.y=v;else if(j==5)rotation.z=v;
        else if(j==6)rotation.w=v;else ratio=v;
    }}
    translation*=exp2(float(exponent-1));
    return true;
}}
bool mapRootAt(int whole,float partial){{
    if(mapAnalyticRoot(whole,partial))return true;
    vec3 ta=vec3(0.0),tb=vec3(0.0);vec4 qa=vec4(0.0,0.0,0.0,1.0),qb=vec4(0.0,0.0,0.0,1.0);float ra=1.0,rb=1.0;
    bool a=false,b=false;
    int n3=bundleBones>0?3:0;
    for(int pass=0;pass<n3;pass++){{
        if(pass==2 && (a || b))break;
        int seq=pass==0?whole:(pass==1?whole+1:whole-1);
        vec3 tt;vec4 qq;float rr;
        if(mapRootKey(seq,tt,qq,rr)){{
            if(pass==1){{b=true;tb=tt;qb=qq;rb=rr;}}
            else {{a=true;ta=tt;qa=qq;ra=rr;}}
        }}
    }}
    if(!a && !b)return false;
    if(!a){{ta=tb;qa=qb;ra=rb;}}
    if(!b){{tb=ta;qb=qa;rb=ra;}}
    rootTrackTranslation=mix(ta,tb,partial);rootTrackRotation=mapSlerp(qa,qb,partial);rootTrackScale=mix(ra,rb,partial);
    return true;
}}
bool mapBoundVisible(vec3 center,float radius){{
    mat4 clip=ProjMat*ModelViewMat;
    for(int axis=0;axis<2;axis++){{
        for(int side=-1;side<=1;side+=2){{
            vec4 plane=vec4(clip[0][3]+float(side)*clip[0][axis],
                            clip[1][3]+float(side)*clip[1][axis],
                            clip[2][3]+float(side)*clip[2][axis],
                            clip[3][3]+float(side)*clip[3][axis]);
            if(dot(plane,vec4(center,1.0))<-radius*length(plane.xyz))return false;
        }}
    }}
    return true;
}}
int mapIndexedPayload(int header,int fmt,int bone){{
    int count=d2(header+36);
    if(fmt>=23){{
        if(bone>=count)return -1;
        int off=d2(header+38+bone*2);
        return off==0?-1:header+off;
    }}
    int low=0,high=count;
    int steps=bundleBones>0?14:0;
    if((fmt>=11 && fmt<=14) || fmt>=19){{
        for(int step=0;step<steps;step++){{
            if(low>=high)break;
            int mid=(low+high)>>1,at=header+38+mid*3;
            if(d2(at)<bone)low=mid+1;else high=mid;
        }}
        if(low>=count)return -1;
        int at=header+38+low*3;
        if(d2(at)!=bone)return -1;
        return header+d2(header+38+count*3+digit(at+2)*2);
    }}
    for(int step=0;step<steps;step++){{
        if(low>=high)break;
        int mid=(low+high)>>1,at=header+38+mid*6;
        if(d2(at+2)<bone)low=mid+1;else high=mid;
    }}
    if(low>=count)return -1;
    int at=header+38+low*6;
    return d2(at)>bone?-1:header+d2(at+4);
}}
float piecewiseFraction=0.0,piecewiseSpan=1.0;
bool nativeStepBand=false;
float decodePackedAt(int mode,int narrow,inout int at,vec4 weights){{
    int a=d3(at);
    if(mode==1){{at+=3;return float(a-1048576)/16384.0;}}
    ivec4 v;
    if(mode==2){{v=ivec4(a,d3(at+3),d3(at+6),d3(at+9));at+=12;}}
    else if(mode==3){{v=ivec4(a,a+digit(at+3)-64,a+digit(at+4)-64,a+digit(at+5)-64);at+=6;}}
    else if(mode==4){{v=ivec4(a,a+d2(at+3)-8192,a+d2(at+5)-8192,a+d2(at+7)-8192);at+=9;}}
    else {{
        int d=narrow==1?a+d2(at+3)-8192:d3(at+3);
        v=ivec4(a,(2*a+d+1)/3,(a+2*d+1)/3,d);
        if(mode==5){{int r=digit(at+6-narrow);v.y+=(r&7)-4;v.z+=((r>>3)&7)-4;at+=7-narrow;}}
        else if(mode==6){{v.y+=digit(at+6-narrow)-64;v.z+=digit(at+7-narrow)-64;at+=8-narrow;}}
        else {{at+=6-narrow;}}
    }}
    return dot(weights,(vec4(v)-1048576.0)/16384.0);
}}
float decodePiecewiseAt(inout int at){{
    int count=digit(at);
    int nextAt=at+(count==0?digit(at+1)*8-3:(count==1?4:count*5-3));
    int p=at+1;
    at=nextAt;
    if(count==0){{
        int n=digit(p++);
        float value=float(d3(p)-1048576)/16384.0;p+=3;
        float halfBand=nativeStepBand?0.00048828125/piecewiseSpan:0.0;
        for(int k=1;k<n;k++){{
            uint bits=uint(d3(p))|(uint(digit(p+3))<<21u)|(uint(digit(p+4))<<28u);p+=5;
            float threshold=uintBitsToFloat(bits),next=float(d3(p)-1048576)/16384.0;p+=3;
            if(piecewiseFraction<threshold-halfBand)return value;
            if(nativeStepBand && piecewiseFraction<threshold+halfBand)return (value+next)*0.5;
            value=next;
        }}
        return value;
    }}
    float previousTime=0.0,previous=float(d3(p)-1048576)/16384.0;p+=3;
    for(int k=1;k<count;k++){{
        float nextTime=k==count-1?1.0:float(d2(p))/16383.0;
        if(k<count-1)p+=2;
        float next=float(d3(p)-1048576)/16384.0;p+=3;
        if(piecewiseFraction<=nextTime)return mix(previous,next,clamp((piecewiseFraction-previousTime)/(nextTime-previousTime),0.0,1.0));
        previous=next;previousTime=nextTime;
    }}
    return previous;
}}
bool mapPose(inout vec3 position,inout vec3 normal,out vec2 uv){{
    uv=UV0;mapRuntime=0;mapHit=0;nativeGeometry=0;mapBandBase=0;mapTex0=ivec4(0);mapTex1=ivec4(0);mapTex2=ivec4(0);
    if(textureSize(Sampler0,0)!=ivec2(128))return true;
    float bandWorldY=position.y+float(CameraBlockPos.y)-CameraOffset.y;
    int bandQuarter=int(floor((bandWorldY+1024.0)/2048.0));
    if(bandQuarter<0 || bandQuarter>3)return true;
    mapBandBase=bandQuarter*4096;
    if(!(all(equal(ivec3(round(texelFetch(Sampler0,ivec2(0,mapBandBase>>7),0).rgb*255.0)),ivec3(127,178,56))) && all(equal(ivec3(round(texelFetch(Sampler0,ivec2(1,mapBandBase>>7),0).rgb*255.0)),ivec3(255,0,0))))){{mapBandBase=0;return true;}}
    position.y-=float(bandQuarter)*2048.0;
    mapRuntime=1;if(!selectNativeGeometry({select_call}))return false;
    int d8=digit(8);if(d8<2 || d8>6)return false;
    mapVertexIndex=outlineVertex(position);if(mapVertexIndex<0)return false;
    int vertex=mapVertexIndex;
    int cube=vertex/24;
    if(cube>=bundleCubes)return false;
    int face=(vertex%24)/4;
    int fv=vertex&3;
    int cAt=bundleCubesOff+cube*14;
    int boneWord=sd2(cAt);
    int bone=boneWord&8191;
    int poseBone=mapBonePoseIdx(bone);
{glow_check}    int d30=digit(30);
    if(d30>=1 && d30<=3){{
        int bit=poseBone*2;int base=d30==3?bundleAppearance:(d30==2?16128:23);
        int flags=digit(base+bit/7)>>(bit%7);
        if(bit%7==6)flags|=digit(base+1+bit/7)<<1;
        if((flags&1)!=0)return false;
        mapHit=(flags>>1)&1;
    }}
    bool orbitClock=d8>=3;
    int d31=digit(31);
    int mapStride=(d31>=2 && d31<=38 && (d31&1)==0)?bundleDenseStride:2048;
    int slotCount=min(14,bundleHistoryEnd/mapStride);
    float clock=GameTime*24000.0;
    int clockBase=0,latestStart=0,latestEnd=0,latestCommit=0,committedEnd=0;
    int sumAt=bundleRootTrack+1273;
    int sumFlag=orbitClock?digit(sumAt):0;
    int activeSlots=slotCount;
    if((sumFlag&1)!=0){{
        activeSlots=min(slotCount,sumFlag>>1);
        latestStart=d3(sumAt+1);
        latestEnd=latestStart+digit(sumAt+4);
        latestCommit=latestStart-digit(sumAt+5);
        committedEnd=latestEnd-digit(sumAt+6);
    }} else if(orbitClock){{
        for(int slot=0;slot<slotCount;slot++){{
            int header=slot*mapStride,span=digit(header+7);
            if(span<1 || span>127)continue;
            int start=d3(header+9);
            int delay=(slot==0?0:clamp(digit(header+27),0,127));
            latestStart=max(latestStart,start);latestEnd=max(latestEnd,start+span);
            latestCommit=max(latestCommit,start-delay);
            if(delay==0)committedEnd=max(committedEnd,start+span);
        }}
    }}
    int loopAt=bundleRootTrack+1261;
    int loopFlag=orbitClock?digit(loopAt):0,loopBase=0,loopPeriod=0,loopRef=0,loopStop=0;
    if(loopFlag==1){{
        loopBase=d3(loopAt+1);loopPeriod=d2(loopAt+4);loopRef=d3(loopAt+6);loopStop=d3(loopAt+9);
    }}
    bool loopOpen=(loopFlag==1 && loopPeriod>0 && loopStop<=loopBase);
    int clockRef=loopOpen?max(latestStart,loopRef):latestStart;
    if(orbitClock)clockBase=(clockRef/1024)*1024;
    int rootBlock=(d3(12)|(digit(15)<<21)|(digit(16)<<28))-33554432;
    float rootFraction=float(d3(17))/1048576.0;
    float originX=float(rootBlock-CameraBlockPos.x)+rootFraction+CameraOffset.x;
    float rootClock=0.0;
    if(orbitClock){{
        int root=d2(34)+48;
        int block=(d3(root)|(digit(root+3)<<21))-33554432;
        float fraction=float(d3(root+4))/1048576.0;
        float originZ=float(block-CameraBlockPos.z)+fraction+CameraOffset.z;
        vec2 orbit=vec2(position.x-originX,position.z-originZ);
        float radius=length(orbit),refLocal=float(clockRef-clockBase),endLocal=float(latestEnd-clockBase),commitLocal=float(latestCommit-clockBase),committedEndLocal=float(committedEnd-clockBase);
        float minClock=loopOpen?(float(min(latestCommit,loopRef)-clockBase)-16.0):(commitLocal-16.0);
        float maxClock=loopOpen?(refLocal+460.0):(endLocal+.5);
        if(radius<{chord_min} || radius>4096.02){{clock=loopOpen?refLocal:committedEndLocal;rootClock=clock;}}
        else {{
            float theta=float(clockRef&1023)*(6.283185307179586/1024.0);
            vec2 axis=vec2(cos(theta),sin(theta));
            clock=refLocal+atan(orbit.y*axis.x-orbit.x*axis.y,dot(orbit,axis))*(1024.0/6.283185307179586);
            rootClock=clamp(clock,minClock,refLocal+460.0);
            if(clock<minClock){{clock=loopOpen?refLocal:committedEndLocal;rootClock=clock;}}
            else if(clock>maxClock)clock=loopOpen?maxClock:endLocal;
        }}
        position.z=originZ;
    }} else {{clock=max(0.0,(position.x-originX)/16.0);rootClock=clock;}}
    position.x=originX;

    bool inLoop=false;float loopWrapped=0.0;
    if(orbitClock && loopFlag==1 && loopPeriod>0){{
        float absClock=float(clockBase)+clock;
        if(absClock>=float(loopBase) && (loopStop<=loopBase || absClock<float(loopStop))){{
            loopWrapped=float(loopBase)+mod(absClock-float(loopBase),float(loopPeriod));
            inLoop=true;
        }}
    }}
    int chosen=-1;float age=1e20;float duration=2.0;int generation=-1;int chosenCommit=-2147483647;
    int retained=-1;float retainedDelta=-1e20;float retainedDuration=1.0;int retainedGeneration=-1;
    if(!inLoop && orbitClock && clock<(float(latestCommit-clockBase)-{floor_lag})){{
        clock=max(0.0,(float(latestCommit-clockBase)-{floor_lag}));
        rootClock=max(rootClock,clock);
    }}
    for(int slot=0;slot<activeSlots;slot++){{
        int header=slot*mapStride,span=digit(header+7);
        if(span<1 || span>127)continue;
        int rawStart=d3(header+9);
        if(inLoop){{
            if(rawStart<loopBase || rawStart>=loopBase+loopPeriod)continue;
            float delta=loopWrapped-float(rawStart);
            if(delta<0.0)continue;
            if(delta<age){{
                age=delta;chosen=slot;duration=float(span);generation=-1;
            }} else if(delta==age){{
                if(generation<0)generation=d3(chosen*mapStride+20);
                int nextGeneration=d3(header+20);
                if(nextGeneration>generation){{chosen=slot;duration=float(span);generation=nextGeneration;}}
            }}
            continue;
        }}
        int start=orbitClock?rawStart-clockBase:rawStart;
        float delta=clock-float(start);
        if(orbitClock && delta<0.0 && delta>=-0.000244140625 && digit(header+8)>=5)delta=0.0;
        if(delta<0.0){{
            if(delta>retainedDelta){{
                retained=slot;retainedDelta=delta;retainedDuration=float(span);retainedGeneration=-1;
            }} else if(delta==retainedDelta){{
                if(retainedGeneration<0)retainedGeneration=d3(retained*mapStride+20);
                int nextGeneration=d3(header+20);
                if(nextGeneration>retainedGeneration){{retained=slot;retainedDuration=float(span);retainedGeneration=nextGeneration;}}
            }}
            continue;
        }}
        int delay=(slot==0?0:clamp(digit(header+27),0,127));
        int commit=start-delay;
        if(commit>chosenCommit || (commit==chosenCommit && delta<age)){{
            age=delta;chosen=slot;duration=float(span);chosenCommit=commit;generation=-1;
        }} else if(commit==chosenCommit && delta==age){{
            if(generation<0)generation=d3(chosen*mapStride+20);
            int nextGeneration=d3(header+20);
            if(nextGeneration>generation){{chosen=slot;duration=float(span);generation=nextGeneration;}}
        }}
    }}
    if(!inLoop && chosen<0 && retained>=0){{chosen=retained;age=0.0;duration=retainedDuration;}}
    if(chosen<0)return false;
    if(!mapRootAt(clockBase+int(floor(rootClock)),fract(rootClock)))return false;
    int chosenHeader=chosen*mapStride;
    int currentFormat=digit(chosenHeader+31);
    if(currentFormat==5 || currentFormat==6 || currentFormat==9 || currentFormat==10 || currentFormat==13 || currentFormat==14 || currentFormat==17 || currentFormat==18 || currentFormat==21 || currentFormat==22 || currentFormat==25 || currentFormat==26 || currentFormat==29 || currentFormat==30 || currentFormat==33 || currentFormat==34 || currentFormat==37 || currentFormat==38){{
        int length=d2(chosenHeader+32);
        float radius=float(d3(chosenHeader+length-3))/256.0;
        if(radius>0.0 && !mapBoundVisible(position+rootTrackTranslation,radius*abs(rootTrackScale)))return false;
    }}

    int slotMode=digit(chosenHeader+8);
    nativeStepBand=(slotMode==4 || slotMode==6);
    float t=clamp(age/duration,0.0,1.0);piecewiseFraction=t;piecewiseSpan=max(duration,1.0);
    vec4 w=vec4(-4.5*(t-1.0/3.0)*(t-2.0/3.0)*(t-1.0),13.5*t*(t-2.0/3.0)*(t-1.0),-13.5*t*(t-1.0/3.0)*(t-1.0),4.5*t*(t-1.0/3.0)*(t-2.0/3.0));

    vec3 origin=mapVec3(cAt+2);
    mat3 edges;
    if((boneWord&8192)==0){{
        vec3 sz=mapVec3(cAt+8);
        edges=mat3(vec3(sz.x,0.0,0.0),vec3(0.0,sz.y,0.0),vec3(0.0,0.0,sz.z));
    }} else {{
        int rAt=bundleRotEdgesOff+sd2(cAt+8)*18;
        edges=mat3(mapVec3(rAt),mapVec3(rAt+6),mapVec3(rAt+12));
    }}
    int corner=mapCorners[face][fv];
    vec3 p=origin+edges*vec3(corner&1,(corner>>1)&1,(corner>>2)&1)+mapOffsetsAt(bone);
{normal_init}
    int dirCount=(currentFormat>=7 && currentFormat<=38)?d2(chosenHeader+36):0;
    int pwTable=0,pwHighCount=0,pwBits=1,pwPerDigit=7,pwEntriesBase=0;
    if(currentFormat>=35 && currentFormat<=38){{
        pwTable=chosenHeader+38+dirCount*2;
        int pwCount=digit(pwTable);pwHighCount=digit(pwTable+1);
        pwBits=pwHighCount<=2?1:(pwHighCount<=4?2:3);
        pwPerDigit=7/pwBits;
        pwEntriesBase=pwTable+2+pwHighCount+(pwCount+pwPerDigit-1)/pwPerDigit;
    }}
    int current=bone;
    int nCh=bundleBones>0?9:0;
    for(int depth=0;depth<bundleDepth;depth++){{
        if(current<0)break;
        int indexedPayload=mapIndexedPayload(chosenHeader,currentFormat,mapBonePoseIdx(current));
        if(indexedPayload<0){{current=mapParentsAt(current);continue;}}
        int packedModeBits=0,piecewiseMask=0,cursor=0;
        if(currentFormat>=35){{
            int descriptor=digit(indexedPayload),id=descriptor&63;
            if(pwHighCount==0){{
                int entry=pwTable+2+id*4;
                packedModeBits=d3(entry)|(digit(entry+3)<<21);
            }} else {{
                int highIndex=(digit(pwTable+2+pwHighCount+id/pwPerDigit)>>((id%pwPerDigit)*pwBits))&((1<<pwBits)-1);
                int entry=pwEntriesBase+id*3;
                packedModeBits=d3(entry)|(digit(pwTable+2+highIndex)<<21);
            }}
            piecewiseMask=(descriptor&64)!=0?d2(indexedPayload+1):0;
            cursor=indexedPayload+((descriptor&64)!=0?3:1);
        }} else if(currentFormat>=31){{
            packedModeBits=d3(indexedPayload)|(digit(indexedPayload+3)<<21);
            piecewiseMask=d2(indexedPayload+4);
            cursor=indexedPayload+6;
        }} else {{
            packedModeBits=d3(indexedPayload)|(digit(indexedPayload+3)<<21);
            cursor=indexedPayload+4;
        }}
        vec3 localPosition=vec3(0.0),rotation=vec3(0.0),scale=vec3(1.0);
        int narrow=(packedModeBits>>27)&1;
        for(int ch=0;ch<nCh;ch++){{
            int mode=(packedModeBits>>(ch*3))&7;
            if(mode!=0){{
                float val=decodePackedAt(mode,narrow,cursor,w);
                if(ch==0)localPosition.x=val;else if(ch==1)localPosition.y=val;else if(ch==2)localPosition.z=val;
                else if(ch==3)rotation.x=val;else if(ch==4)rotation.y=val;else if(ch==5)rotation.z=val;
                else if(ch==6)scale.x=val;else if(ch==7)scale.y=val;else scale.z=val;
            }}
        }}
        if(piecewiseMask!=0){{
            for(int ch=0;ch<nCh;ch++){{
                if((piecewiseMask&(1<<ch))!=0){{
                    float val=decodePiecewiseAt(cursor);
                    if(ch==0)localPosition.x=val;else if(ch==1)localPosition.y=val;else if(ch==2)localPosition.z=val;
                    else if(ch==3)rotation.x=val;else if(ch==4)rotation.y=val;else if(ch==5)rotation.z=val;
                    else if(ch==6)scale.x=val;else if(ch==7)scale.y=val;else scale.z=val;
                }}
            }}
        }}
        vec3 pivot=mapPivotsAt(current);
        vec3 rel=p-pivot;
        bool hasScale=any(notEqual(scale,vec3(1.0)));
        if(hasScale)rel*=scale;
        bool hasRot=any(notEqual(rotation,vec3(0.0)));
{normal_bone}        p=pivot+localPosition+rel;
        current=mapParentsAt(current);
    }}
    p*=vec3(-bundleScale,bundleScale,-bundleScale);
{normal_root}{backface}    position+=p;
    return true;
}}
#else
bool mapPose(inout vec3 position,inout vec3 normal,out vec2 uv){{uv=UV0;mapRuntime=0;mapHit=0;nativeGeometry=0;mapTex0=ivec4(0);mapTex1=ivec4(0);mapTex2=ivec4(0);return true;}}
#endif
'''


def copy_particles(assets: Path, out_assets: Path) -> None:
    """Carries the compiled Snowstorm effects along: ``ModelEngine.loadPack`` reads them from there."""
    if (assets / 'particles').is_dir():
        shutil.copytree(assets / 'particles', out_assets / 'particles', dirs_exist_ok=True)


def copy_pack_extras(source: Path, pack: Path) -> None:
    """Copies everything else the base pack holds (fonts, sounds, GUI sprites, other namespaces).

    Left out: what this builder writes itself (shaders, the CPU item dispatch, pack.mcmeta) and the
    compiled models, whose folders are copied for the selected models only.
    """
    models = ('assets/worldseed/models/mobs/', 'assets/worldseed/textures/item/')
    for path in sorted(source.rglob('*')):
        relative = path.relative_to(source)
        if (not path.is_file() or relative == CPU_ITEM_PATH or relative == Path('pack.mcmeta')
                or SHADERS in relative.parents or relative.as_posix().startswith(models)
                or (relative.parent == Path('assets/worldseed/items') and relative.stem.startswith('map_pose'))):
            continue
        target = pack / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(path, target)


def _generate_shaders(
    models: list[dict[str, Any]],
    overflow_rgb_words: list[int],
    overflow_alpha_words: list[int],
    max_copies: int,
    cubic_base: int,
    playback_lag: int,
    has_emotes: bool,
    vsh_data_len: int = 0,
) -> dict[str, str]:
    def patch(src: str, old: str, new: str) -> str:
        if old not in src:
            raise ValueError(f'Vanilla shader anchor not found: {old!r}')
        return src.replace(old, new)

    has_shader = any(m.get('shader_chunks') for m in models)

    # 1. entity.vsh
    evsh = patch(core_source('entity.vsh'), '#version 330', '#version 330\n#include <minecraft:globals.glsl>')
    main = evsh[evsh.index('void main() {'):].replace('Position', 'mapPosition').replace('Normal', 'mapNormal')
    main = main.replace('gl_mapPosition', 'gl_Position')
    main = main.replace(
        'void main() {',
        'void main() { vec3 mapPosition=Position,mapNormal=Normal;vec2 mapUV;bool mapVisible=mapPose(mapPosition,mapNormal,mapUV);',
    )
    main = main.replace('texCoord0 = UV0;', 'texCoord0 = mapUV;')
    main = main.rsplit('}', 1)[0] + '// WSEE_MAP_POSE_CAPTURE\nif(!mapVisible)gl_Position=vec4(2,2,2,1);\n}\n'
    evsh = evsh[:evsh.index('void main() {')] + _build_universal_vertex_functions(models, max_copies, playback_lag, outline=False, vsh_data_len=vsh_data_len, cubic_base=cubic_base) + main

    # 2. entity.fsh
    efsh = core_source('entity.fsh')
    fsh_helpers = (
        'flat in int mapRuntime;\n'
        'flat in int mapHit;\n'
        'flat in int nativeGeometry;\n'
        'flat in ivec4 mapTex0;\n'
        'flat in ivec4 mapTex1;\n'
        'flat in ivec4 mapTex2;\n'
        + ENTITY_GUARD
        + _digit_decoder_glsl(include_sampler_decl=False, banded=False, shader_data=has_shader)
        + _MAP_TEXTURE_DECODER_GLSL
        + '''vec4 wseeStaticColor(ivec2 pixel){
    if((mapTex0.z&128)!=0)return wseeMapStaticColor(pixel);
    return vec4(0.0);
}
#else
vec4 wseeStaticColor(ivec2 pixel){return vec4(1.0);}
#endif
'''
    )
    efsh = patch(efsh, 'void main() {', fsh_helpers + 'void main() {')
    efsh = patch(
        efsh,
        'vec4 color = texture(Sampler0, texCoord0);',
        'vec4 color = mapRuntime==1?wseeStaticColor(ivec2(floor(texCoord0))):texture(Sampler0, texCoord0);',
    )
    efsh = patch(
        efsh,
        'color *= faceVertexColor * ColorModulator;',
        'if(mapRuntime==1 && mapHit==1)color.rgb=floor(color.rgb*255.0*.7+vec3(76.5,0.0,0.0))/255.0;\n    color *= faceVertexColor * ColorModulator;',
    )

    # 3. rendertype_outline.vsh
    ovsh_legacy = core_source('rendertype_outline.vsh').replace(
        '#version 330',
        '#version 330\n#include <minecraft:globals.glsl>\nuniform sampler2D Sampler0;\nconst vec3 Normal=vec3(0.0);',
    )
    ovsh_legacy = ovsh_legacy.replace('void main()', 'void legacyOutlineMain()', 1)
    ovsh_decls = (
        '\n#define PER_FACE_LIGHTING\n#define ALPHA_CUTOUT .1\n#define WSEE_OUTLINE_PASS\n'
        'out vec3 outlineCorner;\nflat out int outlineCube;\n'
    )
    ovsh_main = '''void main(){
    vec3 p=Position,n=Normal;vec2 uv;
    bool visible=mapPose(p,n,uv);
    if(mapRuntime==0){legacyOutlineMain();return;}
    int corner=max(0,outlineCanonical)&7;
    outlineCube=max(0,mapVertexIndex)/24;
    outlineCorner=vec3(corner&1,(corner>>1)&1,(corner>>2)&1);
    gl_Position=visible?ProjMat*ModelViewMat*vec4(p,1.0):vec4(2,2,2,1);
    vertexColor=vec4(nativeBoneGlowColor,1.0);
    texCoord0=UV0;
}
'''
    ovsh = ovsh_legacy + ovsh_decls + _build_universal_vertex_functions(models, max_copies, playback_lag, outline=True, vsh_data_len=vsh_data_len, cubic_base=cubic_base) + ovsh_main

    # 4. rendertype_outline.fsh
    ofsh = f'''#version 330
#include <minecraft:dynamictransforms.glsl>
uniform sampler2D Sampler0;
in vec4 vertexColor;
in vec2 texCoord0;
in vec3 outlineCorner;
flat in int outlineCube;
flat in int mapRuntime;
flat in int mapHit;
flat in int nativeGeometry;
flat in ivec4 mapTex0;
flat in ivec4 mapTex1;
flat in ivec4 mapTex2;
out vec4 fragColor;
{_digit_decoder_glsl(include_sampler_decl=False, banded=False, shader_data=has_shader)}
{_POPCOUNT_AND_FACE_UV}
{_MAP_TEXTURE_DECODER_GLSL}
const vec3 outlineCorners[24]=vec3[](
    vec3(0,1,0),vec3(0,0,0),vec3(0,0,1),vec3(0,1,1),
    vec3(1,1,1),vec3(1,0,1),vec3(1,0,0),vec3(1,1,0),
    vec3(0,0,1),vec3(0,0,0),vec3(1,0,0),vec3(1,0,1),
    vec3(0,1,0),vec3(0,1,1),vec3(1,1,1),vec3(1,1,0),
    vec3(1,1,0),vec3(1,0,0),vec3(0,0,0),vec3(0,1,0),
    vec3(0,1,1),vec3(0,0,1),vec3(1,0,1),vec3(1,1,1)
);
const int axisFaceToOrder[6]=int[](4,5,0,1,2,3);
vec2 outlinePixelUV(int geomOff,int cube,vec3 corner){{
    vec3 plane=abs(cross(dFdx(corner),dFdy(corner)));
    int axis=plane.x>plane.y?(plane.x>plane.z?0:2):(plane.y>plane.z?1:2);
    int face=axis*2+(corner[axis]>0.5?1:0);
    vec3 start=outlineCorners[face*4];
    vec2 blend=vec2(dot(corner-start,outlineCorners[face*4+1]-start),
                    dot(corner-start,outlineCorners[face*4+3]-start));
    vec2 a,b,c,d;
    if(!decodeFaceUVQuad(geomOff,cube,axisFaceToOrder[face],a,b,c,d))return vec2(-1.0);
    vec2 low=min(min(a,b),min(c,d)),high=max(max(a,b),max(c,d));
    return clamp(mix(mix(a,b,blend.x),mix(d,c,blend.x),blend.y),low+0.001,high-0.001);
}}
void main(){{
    if(mapRuntime==1){{
        vec2 px=outlinePixelUV((mapTex0.z>>8)&{4194303 if has_shader else 16383},outlineCube,outlineCorner);
        if(px.x<0.0)discard;
        bool opaque=(mapTex0.z&128)!=0 && (wseeMapStaticColor(ivec2(floor(px))).a>0.0);
        if(!opaque)discard;
    }} else {{
        if(texture(Sampler0,texCoord0).a==0.0)discard;
    }}
    fragColor=vec4(ColorModulator.rgb*vertexColor.rgb,ColorModulator.a);
}}
'''

    # 5. text.vsh (check all 4 band-quarter rows 0, 32, 64, 96 for 2-way and 4-way map sharing)
    tvsh_rows = ' || '.join(
        f'(all(equal(ivec3(round(texelFetch(Sampler0,ivec2(0,{row}),0).rgb*255.0)),ivec3(127,178,56))) '
        f'&& all(equal(ivec3(round(texelFetch(Sampler0,ivec2(1,{row}),0).rgb*255.0)),ivec3(255,0,0))))'
        for row in (0, 32, 64, 96)
    )
    tvsh_marker = f'all(equal(textureSize(Sampler0,0),ivec2(128))) && ({tvsh_rows})'
    tvsh = patch(core_source('text.vsh'), 'layout(location = 0) in vec3 Position;', 'uniform sampler2D Sampler0;\nlayout(location = 0) in vec3 Position;')
    tvsh = patch(tvsh, 'texCoord0 = UV0;', f'texCoord0 = UV0;if({tvsh_marker})gl_Position=vec4(2,2,2,1);')

    # The shader-compiled models' data table goes at the end of each shader that reads it.
    mark = SHADER_DATA_MARK if has_shader else ''
    generated = {
        'entity.vsh': evsh + mark,
        'entity.fsh': efsh + mark,
        'rendertype_outline.vsh': ovsh + mark,
        'rendertype_outline.fsh': ofsh + mark,
        'text.vsh': tvsh,
    }
    if has_emotes:
        generated['entity.vsh'] = player_emote_shader.merge_vertex(generated['entity.vsh'])
        generated['entity.fsh'] = player_emote_shader.merge_fragment(generated['entity.fsh'])
    return generated


def _carrier_copy_entry(t: dict[str, Any], map_id: int, shift_y: float) -> dict[str, Any]:
    tr = list(t['translation'])
    if shift_y != 0.0:
        tr[1] = tr[1] + shift_y
    return {
        'type': 'minecraft:special',
        'base': 'worldseed:item/map_pose_base',
        'transformation': {
            **t,
            'translation': tr,
            'right_rotation': [round(x, 7) for x in t['right_rotation']],
        },
        'model': {
            'type': 'minecraft:copper_golem_statue',
            'texture': f'minecraft:map/{map_id}',
            'pose': 'standing',
        },
    }


def _chunk_lod_models(
    all_transforms: list[dict[str, Any]],
    copies: int,
    map_id: int,
    lod_counts: list[int],
    shift_y: float = 0.0,
) -> list[dict[str, Any]]:
    full = [_carrier_copy_entry(t, map_id, shift_y) for t in all_transforms[:copies]]
    if not lod_counts:
        return full
    lods = [(lvl, cnt) for lvl, cnt in enumerate(lod_counts, 1)]
    cuts = sorted({cnt for _, cnt in lods if cnt} | {len(full)})
    parts: list[dict[str, Any]] = []
    prev = 0
    for cut in cuts:
        part = full[prev:cut]
        if not part:
            continue
        hide_at = min((lvl for lvl, cnt in lods if cnt <= prev), default=None)
        if hide_at is None:
            parts.extend(part)
        else:
            sub = part[0] if len(part) == 1 else {'type': 'minecraft:composite', 'models': part}
            parts.append({
                'type': 'minecraft:range_dispatch',
                'property': 'minecraft:custom_model_data',
                'index': 1,
                'entries': [{'threshold': float(hide_at), 'model': {'type': 'minecraft:empty'}}],
                'fallback': sub,
            })
        prev = cut
    return parts


def _carrier_item(m: dict[str, Any], transforms: list[dict[str, Any]], cubic_base: int, map_ids: list[int],
                  shift_y: float = 0.0) -> dict[str, Any]:
    """The item model of one instance: paired carriers, and the cubic ones it shows while it glows."""
    build = _build_shader_carrier_item if m['shader_chunks'] else _build_carrier_item
    maps = map_ids[0] if m['shader_chunks'] else map_ids
    cubic = transforms[cubic_base:]
    if not m['paired']:
        return build(cubic, m['cubic_copies'], maps, m['chunk_lods'], shift_y)
    return {
        'type': 'minecraft:range_dispatch',
        'property': 'minecraft:custom_model_data',
        'index': 1,
        'entries': [{'threshold': 8.0, 'model': build(cubic, m['cubic_copies'], maps, [[]] * len(m['chunks']), shift_y)}],
        'fallback': build(transforms, m['chunk_copies'], maps, m['chunk_lods'], shift_y),
    }


def _choose_paired(models: list[dict[str, Any]]) -> None:
    """Pairs opposite cube sides in every model the pack has room for.

    A paired model needs half the copies in view but ships both carriers, and the client parses
    every piece of the pack. Crowd models come first.
    """
    def pieces(m: dict[str, Any], paired: bool) -> int:
        return m['channels'] * (sum(m['cubic_copies']) + (sum(m['paired_copies']) if paired else 0))

    total = sum(pieces(m, False) for m in models)
    for m in sorted(models, key=lambda m: (not m['shader_blobs'], pieces(m, True) - pieces(m, False))):
        added = pieces(m, True) - pieces(m, False)
        m['paired'] = total + added <= CARRIER_PIECE_WARN_THRESHOLD
        total += added if m['paired'] else 0
        m['chunk_copies'] = m['paired_copies'] if m['paired'] else m['cubic_copies']
        m['chunk_lods'] = _detail_levels([c[2] for c in m['chunks']], PAIRED_CUBES_PER_COPY if m['paired'] else CUBES_PER_COPY)
        m['detail_levels'] = len(m['chunk_lods'][0])


def _shader_chunk_rows(m: dict[str, Any], cubic_base: int) -> list[tuple[int, int, int]]:
    """(first carrier copy, vertex table offset, texture table offset) per chunk and carrier."""
    rows = []
    for base, copies in ([(0, m['paired_copies'])] if m['paired'] else []) + [(cubic_base, m['cubic_copies'])]:
        for count, (vsh_off, fsh_off) in zip(copies, m['shader_blobs']):
            rows.append((base, vsh_off, fsh_off))
            base += count
    return rows


def _build_carrier_item(
    all_transforms: list[dict[str, Any]],
    chunk_copies: list[int],
    map_ids: list[int],
    chunk_lods: list[list[int]],
    shift_y: float = 0.0,
) -> dict[str, Any]:
    entries: list[dict[str, Any]] = []
    for copies, map_id, lod_counts in zip(chunk_copies, map_ids, chunk_lods):
        entries.extend(_chunk_lod_models(all_transforms, copies, map_id, lod_counts, shift_y))
    return {'type': 'minecraft:composite', 'models': entries}


def _build_shader_carrier_item(
    all_transforms: list[dict[str, Any]],
    chunk_copies: list[int],
    map_id: int,
    chunk_lods: list[list[int]],
    shift_y: float,
) -> dict[str, Any]:
    """A shader-compiled model's carrier: every chunk on the one map, its copies stacked after the last chunk's."""
    entries: list[dict[str, Any]] = []
    start = 0
    for copies, lod_counts in zip(chunk_copies, chunk_lods):
        entries.extend(_chunk_lod_models(all_transforms[start:], copies, map_id, lod_counts, shift_y))
        start += copies
    return {'type': 'minecraft:composite', 'models': entries}


def _shader_data_block(digits: list[int], stage: str, const: bool, guarded: bool) -> str:
    """The shader-compiled models' digits as a table of uvec4, 16 seven-bit digits each, and its reader."""
    if not digits:
        digits = [0] * 16
    digits = digits + [0] * (-len(digits) % 16)
    words = [digits[i] | digits[i + 1] << 7 | digits[i + 2] << 14 | digits[i + 3] << 21 for i in range(0, len(digits), 4)]
    rows = ','.join(f'uvec4({words[i]}u,{words[i + 1]}u,{words[i + 2]}u,{words[i + 3]}u)' for i in range(0, len(words), 4))
    block = (
        f'{"const " if const else ""}uvec4 wseeShaderData[]=uvec4[]({rows});\n'
        'int wseeShaderDigit(int i){uint w=wseeShaderData[i>>4][(i>>2)&3];return int((w>>uint((i&3)*7))&127u);}\n'
    )
    if not const:
        # NVIDIA's Vulkan driver reserves gigabytes of VRAM for a large const table in a fragment
        # shader; a private table in small pieces costs it nothing.
        block = chunk_tables(block, stage)
    return ENTITY_GUARD + block + '#endif\n' if guarded else block


def _model_folder(item_model: Any) -> str | None:
    ref = item_model.get('model') if isinstance(item_model, dict) else None
    if not isinstance(ref, str) or not ref.startswith('worldseed:mobs/'):
        return None
    parts = ref.removeprefix('worldseed:mobs/').split('/')
    return '/'.join(parts[:-2]) if len(parts) > 2 else None


def crowds_outside_shaders(models: list[dict[str, Any]]) -> list[str]:
    """Models that may fill more than CROWD_MAPS map textures at once without being shader-compiled."""
    return [m['model_id'] for m in models
            if not m['shader_chunks'] and m['channels'] * len(m['chunks']) // (2 if m['half_map'] else 1) > CROWD_MAPS]


def build(
    assets: Path,
    model_ids: list[str],
    out: Path,
    channels: int = 64,
    scale: float = 1.0,
    cpu_models: list[str] = (),
    playback_lag: int = 3,
    shader_target: str = 'both',
    overflow_budget_kb: int = 112,
    shader_models: list[str] = (),
    model_channels: dict[str, int] | None = None,
) -> dict[str, Any]:
    """Builds the pack.

    ``shader_models`` are the GPU models whose mesh and texture are compiled into the shaders
    instead of stored in their maps: an instance then needs one map, or a share of one, which
    keeps crowds fast, and each such model adds to the first load. ``model_channels`` gives a
    model its own limit of simultaneous GPU instances; the others get ``channels``.
    """
    if not 1 <= len(model_ids) <= 16382:
        raise ValueError('Expected 1..16382 GPU models')
    if not 1 <= channels <= 1024:
        raise ValueError('Expected 1..1024 channels per model')
    model_channels = dict(model_channels or {})
    for mid in list(shader_models) + list(model_channels):
        if mid not in model_ids:
            raise ValueError(f'{mid} is not one of the GPU models')
    for mid, count in model_channels.items():
        if not 1 <= count <= 1024:
            raise ValueError(f'Expected 1..1024 instances for {mid}')
    shader_set = set(shader_models)
    digit_of = {color: digit for digit, color in enumerate(_PALETTE_IDS)}
    vsh_digits: list[int] = []
    fsh_digits: list[int] = []
    if shader_target not in ('default', 'apple', 'both'):
        raise ValueError('shader_target must be default, apple, or both')

    assets = assets.resolve()
    out = out.resolve()
    if out.exists():
        shutil.rmtree(out)
    out.parent.mkdir(parents=True, exist_ok=True)

    # Cache export_runtime_model's pack index once across all models for ~20x faster export.
    orig_pack_index = erm._pack_index
    cached_index = orig_pack_index(assets)
    erm._pack_index = lambda root: cached_index if Path(root).resolve() == assets else orig_pack_index(root)

    try:
        models: list[dict[str, Any]] = []
        seen_ids: set[str] = set()
        for slot, mid in enumerate(model_ids, 1):
            if mid in seen_ids:
                raise ValueError(f'Duplicate GPU model: {mid}')
            seen_ids.add(mid)
            gid = slot + (slot >= _LEGACY_GID)
            contract = erm.export_model(assets, mid, scale)
            atlas = _compose_unpadded_atlas(contract, assets)
            n_bones = len(contract['bones'])
            is_shader = mid in shader_set
            slot_bytes, band_bytes, layout = _choose_smooth_band(n_bones, is_shader, checked_pose_bytes(assets, mid))
            # Shader-compiled blobs live in wseeShaderData, not the map, so chunks can use the full
            # 14-bit address range (16,256 B) instead of being constrained by the dynamic band size.
            chunks = _partition_zero_downscale(contract, atlas, 128 if is_shader else band_bytes)
            _, gmeta = mrd.encode_geometry(contract, atlas.width, atlas.height)
            root_track = layout.glow_offset - native_lookahead_shader.ROOT_TRACK_BYTES
            shader_blobs = None
            share = 1
            if is_shader:
                # Split geometry (+ 24-byte texture header) for vertex shaders vs texture body for
                # entity.fsh so each stage only compiles the digits it actually reads.
                shader_blobs = []
                for blob, _, _ in chunks:
                    digs = [digit_of[color] for color in blob]
                    tex_rel = digs[10] | (digs[11] << 7)
                    vsh_off = len(vsh_digits)
                    fsh_off = len(fsh_digits)
                    if tex_rel > 0:
                        vsh_digits.extend(digs[:tex_rel + 24])
                        fsh_digits.extend(digs[tex_rel:])
                    else:
                        vsh_digits.extend(digs)
                    shader_blobs.append((vsh_off, fsh_off))
                share = mrd.MAP_SIZE // (-(-band_bytes // 4096) * 4096)
                share = 4 if share >= 4 else 2 if share >= 2 else 1
            half_map = shader_blobs is None and len(chunks) == 1 and (band_bytes + len(chunks[0][0]) <= mrd.MAP_SIZE // 2)
            models.append(dict(
                shader_blobs=shader_blobs,
                share=share,
                channels=model_channels.get(mid, channels),
                id=gid,
                model_id=mid,
                scale=scale,
                contract=contract,
                chunks=chunks,
                cubic_copies=[c[1] for c in chunks],
                paired_copies=[-(-c[1] * CUBES_PER_COPY // PAIRED_CUBES_PER_COPY) for c in chunks],
                half_map=half_map,
                band_bytes=band_bytes,
                dense_slot_bytes=slot_bytes,
                appearance_offset=layout.appearance_offset,
                glow_offset=layout.glow_offset,
                root_track=root_track,
                hierarchy_depth=gmeta['hierarchy_depth'],
                overflow_rgb_base=0,
                overflow_alpha_base=0,
            ))
    finally:
        erm._pack_index = orig_pack_index

    # Zero downscaling and zero entity.fsh overflow tables: 100% of models live in Sampler0 maps!
    overflow_rgb_words: list[int] = []
    overflow_alpha_words: list[int] = []
    _choose_paired(models)

    def stacked(m: dict[str, Any], copies: list[int]) -> int:
        return sum(copies) if m['shader_blobs'] else max(copies)

    cubic_base = max((stacked(m, m['paired_copies']) for m in models if m['paired']), default=0)
    max_copies = cubic_base + max(stacked(m, m['cubic_copies']) for m in models)
    for m in models:
        m['shader_chunks'] = _shader_chunk_rows(m, cubic_base) if m['shader_blobs'] else None
    has_emotes = player_emote_shader.uses_player_emotes(assets / 'resourcepack')
    generated = _generate_shaders(
        models, overflow_rgb_words, overflow_alpha_words, max_copies, cubic_base, playback_lag, has_emotes,
        vsh_data_len=len(vsh_digits),
    )
    particle_shader.add_particles(generated, assets / 'resourcepack')
    finalized = {
        filename: finalize(src, *filename.rsplit('.', 1))
        for filename, src in generated.items()
    }

    # Build staged output atomically.
    with tempfile.TemporaryDirectory(prefix='.worldseed-mapres-', dir=out.parent) as tmp:
        staged = Path(tmp) / 'bundle'
        pack = staged / 'pack'
        pack.mkdir(parents=True)

        # Copy base resourcepack assets (sounds, particles, CPU models/textures, pack.mcmeta, etc.)
        src_pack = assets / 'resourcepack'
        (pack / 'pack.mcmeta').write_text(pack_mcmeta('WSEE map-resident GPU animation, Minecraft 26.4.1'))
        # Copy CPU model mappings & textures for all selected GPU + CPU models.
        all_selected = [m['model_id'] for m in models] + [c for c in cpu_models if c not in seen_ids]
        orig_mappings = json.loads((assets / 'model_mappings.json').read_text())
        orig_item = json.loads((src_pack / CPU_ITEM_PATH).read_text())['model']
        orig_by_cmd = {e['threshold']: e['model'] for e in orig_item['entries']}

        mappings: dict[str, Any] = {}
        cpu_entries: list[dict[str, Any]] = []
        cpu_cmd = 1
        needed_folders: set[str] = set()
        for mid in all_selected:
            selected = {k: v for k, v in orig_mappings.items() if k.startswith(mid + '/')}
            if not selected:
                raise ValueError(f'Missing CPU model mappings: {mid}')
            for k, v in sorted(selected.items()):
                nv = dict(v)
                new_ids = {}
                for st, old in sorted(v['id'].items()):
                    if old not in orig_by_cmd:
                        raise ValueError(f'Missing CPU item definition for {k}/{st}')
                    new_ids[st] = cpu_cmd
                    cpu_entries.append(dict(threshold=cpu_cmd, model=orig_by_cmd[old]))
                    cpu_cmd += 1
                    f = _model_folder(orig_by_cmd[old])
                    if f:
                        needed_folders.add(f)
                nv['id'] = new_ids
                mappings[k] = nv

        for folder in sorted(needed_folders):
            for prefix in ('assets/worldseed/models/mobs', 'assets/worldseed/textures/item'):
                src_dir = src_pack / prefix / folder
                if src_dir.is_dir():
                    shutil.copytree(src_dir, pack / prefix / folder, dirs_exist_ok=True)

        copy_pack_extras(src_pack, pack)

        # Write CPU assets directory (assets/model_mappings.json, assets/models/<id>, assets/resourcepack symlink)
        out_assets = staged / 'assets'
        out_assets.mkdir(parents=True)
        (out_assets / 'model_mappings.json').write_text(json.dumps(mappings, separators=(',', ':')))
        (out_assets / 'resourcepack').symlink_to('../pack', target_is_directory=True)
        for mid in all_selected:
            dst = out_assets / 'models' / mid
            dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.copytree(assets / 'models' / mid, dst)
        copy_particles(assets, out_assets)

        cpu_item_dst = pack / CPU_ITEM_PATH
        cpu_item_dst.parent.mkdir(parents=True, exist_ok=True)
        cpu_item_dst.write_text(json.dumps(
            dict(model=dict(type='range_dispatch', property='custom_model_data', entries=cpu_entries)),
            separators=(',', ':'),
        ))

        # Write map_pose_base.json
        base_model_dst = pack / 'assets/worldseed/models/item/map_pose_base.json'
        base_model_dst.parent.mkdir(parents=True, exist_ok=True)
        base_model_dst.write_text(json.dumps({
            'textures': {'particle': 'minecraft:block/copper_block'},
            'display': {'fixed': {'rotation': [0, 0, 0], 'translation': [0, 0, 0], 'scale': [1, 1, 1]}},
        }))

        # Precompute carrier transforms up to max_copies once
        all_transforms = outline_carrier.carrier(max_copies)['transforms']

        # Emit per-model manifests, static_geometry.bin, item dispatch JSONs, and render-pack.json entries
        entries = []
        next_map_id = 784322
        default_channels = channels
        for m in models:
            gid = m['id']
            mdest = staged / 'models' / str(gid)
            mdest.mkdir(parents=True)
            chunks = m['chunks']
            channels = m['channels']
            extra_files = []
            if not m['shader_chunks']:
                (mdest / 'static_geometry.bin').write_bytes(chunks[0][0])
            for ci in range(1, len(chunks) if not m['shader_chunks'] else 0):
                fname = f'static_geometry_{ci}.bin'
                (mdest / fname).write_bytes(chunks[ci][0])
                extra_files.append(fname)

            bones_out = [
                dict(name=b['name'], parent=b.get('parent'), pivot=b['pivot'], offset=b['offset'], probes=b['probes'])
                for b in m['contract']['bones']
            ]
            manifest = dict(
                version=1,
                model_id=m['model_id'],
                scale=float(m['scale']),
                bones=bones_out,
                palette_ids=_PALETTE_IDS,
                native_progress=True,
                native_appearance=True,
                native_root=True,
                compact_native_pose=True,
                native_outline=True,
                dense_native_history=True,
                sparse_native_pose=True,
                bounded_native_pose=True,
                extended_native_rig=True,
                indexed_native_pose=True,
                native_hierarchy_depth=m['hierarchy_depth'],
                packed_native_samples=True,
                native_expressions=[],
                piecewise_native_pose=True,
                piecewise_header_table=True,
                native_committed_floor_ticks=playback_lag + 1,
                native_playback_lag_ticks=playback_lag,
                native_fractional_steps=True,
                native_bone_glow=True,
                native_bone_glow_offset=m['glow_offset'],
                native_root_translation_exponent=4,
                native_orbit_clock=True,
                shared_native_channels=False,
                native_geometry_id=gid,
                native_integer_steps=True,
                native_root_track=True,
                native_band_bytes=m['band_bytes'],
                native_dense_slot_bytes=m['dense_slot_bytes'],
                native_sampled_expressions=True,
                native_static_geometry_file='static_geometry.bin',
                native_static_geometry_offset=m['band_bytes'],
            )
            if m['shader_chunks']:
                del manifest['native_static_geometry_file'], manifest['native_static_geometry_offset']
            if extra_files:
                manifest['native_extra_static_geometry_files'] = extra_files
            (mdest / 'runtime_manifest.json').write_text(json.dumps(manifest, separators=(',', ':')))

            item_model_id = f'worldseed:map_pose_g{gid}'
            slot_entries = []
            bindings = []
            if m['shader_chunks']:
                # Nothing but the dynamic band is in the map: up to four instances share one.
                share = m['share']
                for ch in range(channels):
                    map_slot, part = divmod(ch, share)
                    map_id = next_map_id + map_slot
                    band_offset = part * (mrd.MAP_SIZE // share)
                    slot_entries.append({
                        'threshold': float(ch),
                        'model': _carrier_item(m, all_transforms, cubic_base, [map_id], float(band_offset // 4096 * 2048)),
                    })
                    bindings.append(dict(map_id=map_id, item_model=item_model_id, item_slot=ch,
                                         band_offset=band_offset, band_bytes=m['band_bytes']))
                next_map_id += (channels + share - 1) // share
            elif m['half_map']:
                # 2-way half-map sharing: two instances share one 128x128 map (band 0 and band 8192)!
                for ch in range(channels):
                    map_slot, half = divmod(ch, 2)
                    map_id = next_map_id + map_slot
                    band_offset = half * (mrd.MAP_SIZE // 2)
                    shift_y = float(half * 4096)
                    slot_entries.append({
                        'threshold': float(ch),
                        'model': _carrier_item(m, all_transforms, cubic_base, [map_id], shift_y),
                    })
                    bindings.append(dict(
                        map_id=map_id,
                        item_model=item_model_id,
                        item_slot=ch,
                        band_offset=band_offset,
                        band_bytes=m['band_bytes'],
                    ))
                next_map_id += (channels + 1) // 2
            else:
                for ch in range(channels):
                    map_ids = [next_map_id + k for k in range(len(chunks))]
                    next_map_id += len(chunks)
                    slot_entries.append({
                        'threshold': float(ch),
                        'model': _carrier_item(m, all_transforms, cubic_base, map_ids),
                    })
                    b_entry: dict[str, Any] = dict(
                        map_id=map_ids[0],
                        item_model=item_model_id,
                        item_slot=ch,
                        band_offset=0,
                        band_bytes=m['band_bytes'],
                    )
                    if len(map_ids) > 1:
                        b_entry['extra_map_ids'] = map_ids[1:]
                    bindings.append(b_entry)
            item_dst = pack / f'assets/worldseed/items/map_pose_g{gid}.json'
            item_dst.parent.mkdir(parents=True, exist_ok=True)
            item_dst.write_text(json.dumps({
                'model': {
                    'type': 'minecraft:range_dispatch',
                    'property': 'minecraft:custom_model_data',
                    'index': 0,
                    'entries': slot_entries,
                }
            }, separators=(',', ':')))

            entries.append(dict(
                runtime_only=True,
                runtime_manifest=f'models/{gid}/runtime_manifest.json',
                channels=bindings,
                detail_levels=m['detail_levels'],
                glow_carrier=m['paired'],
            ))

        (staged / 'render-pack.json').write_text(json.dumps(dict(version=1, models=entries), indent=2))

        outline_digits = vsh_digits + fsh_digits

        def write_shaders_and_zip(zip_path: Path, transform, const_data: bool = True):
            for filename, src in finalized.items():
                dst = pack / SHADERS / filename
                dst.parent.mkdir(parents=True, exist_ok=True)
                family, stage = filename.rsplit('.', 1)
                text = transform(src, stage)
                if SHADER_DATA_MARK in text:
                    if stage == 'vsh':
                        stage_digits = vsh_digits
                    elif family == 'entity':
                        stage_digits = fsh_digits
                    else:
                        stage_digits = outline_digits
                    text = text.replace(SHADER_DATA_MARK, _shader_data_block(stage_digits, stage, const_data, family == 'entity'))
                dst.write_text(text)
            with zipfile.ZipFile(zip_path, 'w', zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
                for p in sorted(pack.rglob('*')):
                    if p.is_file():
                        zf.write(p, p.relative_to(pack))

        apple_zip_bytes = None
        if shader_target == 'apple':
            write_shaders_and_zip(staged / 'resource-pack.zip', lambda s, st: const_tables(s))
        else:
            if shader_target == 'both':
                apple_zip = staged / 'resource-pack-apple.zip'
                write_shaders_and_zip(apple_zip, lambda s, st: const_tables(s))
                apple_zip_bytes = apple_zip.stat().st_size
            # The default pack uses const tables too. These shaders hold a few hundred table
            # entries whatever the model count, so const costs NVIDIA no extra VRAM (679 MiB,
            # 3.3 s cold on an RTX 5060 Ti with 200 models), and it is the only layout NVIDIA's
            # OpenGL backend links: with private tables every inlined read of a table takes
            # its own copy there and the link fails with C5041, which makes the client discard
            # the whole server pack.
            write_shaders_and_zip(staged / 'resource-pack.zip', lambda s, st: const_tables(s), const_data=False)

        vsh_entries = (len(vsh_digits) + 15) // 16
        fsh_entries = (len(fsh_digits) + 15) // 16
        shader_entries = (len(outline_digits) + 15) // 16
        if shader_entries > SHADER_DATA_WARN_ENTRIES:
            print(
                f'WARNING: The shader-compiled models take {shader_entries:,} table entries. Every entry adds to '
                f'the first load of the pack, and NVIDIA\'s OpenGL backend cannot link a shader with more than '
                f'about {SHADER_DATA_WARN_ENTRIES:,}. Keep --shader-model for the few models that appear in crowds.',
                file=sys.stderr,
            )
        # The legacy pack: the same pack without the shaders or GPU carrier items, for players who
        # render on the CPU (OpenGL backend, slow computers). Same item IDs, so one model_mappings.json serves both.
        with zipfile.ZipFile(staged / 'resource-pack-legacy.zip', 'w', zipfile.ZIP_DEFLATED, compresslevel=6) as legacy:
            for path in sorted(pack.rglob('*')):
                if not path.is_file():
                    continue
                rel = path.relative_to(pack)
                if SHADERS in rel.parents:
                    continue
                if rel.parts[:2] == ('assets', 'worldseed') and rel.name.startswith('map_pose'):
                    continue
                legacy.write(path, rel)

        total_maps_per_instance = sum(1 if m['shader_chunks'] else len(m['chunks']) for m in models)
        total_carrier_pieces = sum(m['channels'] * (sum(m['cubic_copies']) + (sum(m['paired_copies']) if m['paired'] else 0)) for m in models)
        channels = max(m['channels'] for m in models)
        if total_carrier_pieces > CARRIER_PIECE_WARN_THRESHOLD:
            print(
                f'WARNING: Pack emits {total_carrier_pieces:,} carrier pieces '
                f'({len(models)} models, up to {channels} instances each), exceeding the ~{CARRIER_PIECE_WARN_THRESHOLD:,} '
                f'safe budget for a 2 GB Minecraft client heap. Clients with 2 GB RAM may run out of memory '
                f'loading the pack; lower --channels and --max-instances (largest is {channels}) or reduce GPU model count.',
                file=sys.stderr,
            )
        for name in crowds_outside_shaders(models):
            print(
                f'TIP: {name} can have hundreds of copies in view, but it is in the default tier, which is slow in '
                f'crowds that large. If you expect them, set shader() on the model (--shader-model).',
                file=sys.stderr,
            )
        half_map_models = sum(1 for m in models if m['half_map'])
        multi_map_models = sum(1 for m in models if len(m['chunks']) > 1 and not m['shader_chunks'])
        report = dict(
            mode='map_resident_zero_downscale',
            model_count=len(models),
            cpu_model_count=len(cpu_models),
            half_map_models=half_map_models,
            single_map_models=len(models) - multi_map_models,
            multi_map_models=multi_map_models,
            shader_models=sorted(m['model_id'] for m in models if m['shader_chunks']),
            shader_table_entries=shader_entries,
            shader_vsh_entries=vsh_entries,
            shader_fsh_entries=fsh_entries,
            model_channels={m['model_id']: m['channels'] for m in models if m['model_id'] in model_channels},
            total_maps_per_instance=total_maps_per_instance,
            total_carrier_pieces=total_carrier_pieces,
            overflow_rgb_bytes=0,
            overflow_alpha_bytes=0,
            downscaled_models=[],
            channels_per_type=default_channels,
            shader_target=shader_target,
            shader_bytes={k: (pack / SHADERS / k).stat().st_size for k in finalized},
            zip_bytes=(staged / 'resource-pack.zip').stat().st_size,
        )
        if apple_zip_bytes is not None:
            report['apple_zip_bytes'] = apple_zip_bytes
        (staged / 'bundle-report.json').write_text(json.dumps(report, indent=2))
        staged.rename(out)
        return report


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--assets', type=Path, required=True)
    parser.add_argument('--model', action='append', required=True)
    parser.add_argument('--cpu-model', action='append', default=[])
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('--channels', type=int, default=64)
    parser.add_argument('--scale', type=float, default=1.0)
    parser.add_argument('--playback-lag', type=int, default=3)
    parser.add_argument('--shader-target', choices=('default', 'apple', 'both'), default='both')
    parser.add_argument('--overflow-budget-kb', type=int, default=112)
    parser.add_argument('--shader-model', action='append', default=[],
                        help='A --model whose mesh and texture are compiled into the shaders (repeatable)')
    parser.add_argument('--max-instances', action='append', default=[], metavar='MODEL=N',
                        help='Simultaneous GPU instances for one model instead of --channels (repeatable)')
    args = parser.parse_args()
    model_channels = {}
    for item in args.max_instances:
        model, _, count = item.rpartition('=')
        if not model or not count.isdigit():
            parser.error(f'--max-instances expects MODEL=N, not {item!r}')
        model_channels[model] = int(count)
    report = build(
        assets=args.assets,
        model_ids=args.model,
        out=args.out,
        channels=args.channels,
        scale=args.scale,
        cpu_models=args.cpu_model,
        playback_lag=args.playback_lag,
        shader_target=args.shader_target,
        overflow_budget_kb=args.overflow_budget_kb,
        shader_models=args.shader_model,
        model_channels=model_channels,
    )
    print(json.dumps(report, indent=2))


if __name__ == '__main__':
    main()
