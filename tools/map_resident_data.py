"""Map-resident static geometry & adaptive 4-bucket tiled texture encoder for O(1)-shader GPU bundles.

Packs a model's static bone hierarchy, cube geometry, per-face UVs, and (when it fits)
lossless 24-bit RGB sparse-block 4-bucket tiled texture into 7-bit map palette digits written once
into the tail rows of the model's 128x128 Sampler0 map.

Models whose textures exceed the remaining map budget are encoded with the exact same 4-bucket
sparse tiled format into a single compact 32-bit word stream for entity.fsh (and a tiny 1-bit
alpha mask for rendertype_outline.fsh).
"""
from __future__ import annotations

import json
import math
from dataclasses import dataclass
from pathlib import Path
from typing import Any

import numpy as np
from PIL import Image

_PALETTE_JSON = Path(__file__).resolve().parent / 'protocol' / 'map_palette.json'
_PALETTE_IDS: list[int] | None = None


def palette_ids() -> list[int]:
    global _PALETTE_IDS
    if _PALETTE_IDS is None:
        _PALETTE_IDS = json.loads(_PALETTE_JSON.read_text())['ids']
    return _PALETTE_IDS


MAP_WIDTH = 128
MAP_SIZE = MAP_WIDTH * MAP_WIDTH  # 16,384 pixels (7-bit digits)

# Canonical 6 faces matching export_runtime_model.py & build_gpu_map_pose_probe.py
FACE_ORDER = ('down', 'up', 'north', 'south', 'west', 'east')
PROBE_FACE_CORNERS = {
    'down':  [(0, 0, 1), (0, 0, 0), (1, 0, 0), (1, 0, 1)],
    'up':    [(0, 1, 0), (0, 1, 1), (1, 1, 1), (1, 1, 0)],
    'north': [(1, 1, 0), (1, 0, 0), (0, 0, 0), (0, 1, 0)],
    'south': [(0, 1, 1), (0, 0, 1), (1, 0, 1), (1, 1, 1)],
    'west':  [(0, 1, 0), (0, 0, 0), (0, 0, 1), (0, 1, 1)],
    'east':  [(1, 1, 1), (1, 0, 1), (1, 0, 0), (1, 1, 0)],
}


def _d2(val: int) -> list[int]:
    if not (0 <= val < 16384):
        raise ValueError(f'14-bit unsigned out of range: {val}')
    return [val & 127, (val >> 7) & 127]


def _s14(val: float, shift: int) -> list[int]:
    scale = 1 << shift
    q = int(round(val * scale)) + 8192
    if not (0 <= q < 16384):
        raise ValueError(f'14-bit signed out of range: val={val} shift={shift} q={q}')
    return [q & 127, (q >> 7) & 127]


def _pack_fixed_7bit(values: np.ndarray, width: int) -> list[int]:
    """Vectorized LSB-first packer of fixed-width unsigned ints into 7-bit map digits."""
    arr = np.asarray(values, dtype=np.uint64).ravel()
    if len(arr) == 0:
        return []
    total_bits = len(arr) * width
    n_digits = (total_bits + 6) // 7
    out = np.zeros(n_digits, dtype=np.uint8)
    bit_pos = np.arange(len(arr), dtype=np.int64) * width
    cur_d = bit_pos // 7
    cur_off = bit_pos % 7
    rem_val = arr.copy()
    rem_bits = np.full(len(arr), width, dtype=np.int64)
    for _ in range((width + 6) // 7 + 1):
        active = rem_bits > 0
        if not np.any(active):
            break
        take = np.minimum(rem_bits[active], 7 - cur_off[active])
        take_u = take.astype(np.uint64)
        mask = (np.uint64(1) << take_u) - np.uint64(1)
        chunk = ((rem_val[active] & mask) << cur_off[active].astype(np.uint64)).astype(np.uint8)
        np.bitwise_or.at(out, cur_d[active], chunk)
        rem_val[active] >>= take_u
        rem_bits[active] -= take
        cur_d[active] += 1
        cur_off[active] = 0
    return out.tolist()


def _pack_bitstream_7bit(bits_list: list[tuple[int, int]]) -> list[int]:
    """Pack variable-width (unsigned_val, width) tuples into 7-bit digits (LSB-first)."""
    out: list[int] = []
    acc = 0
    nb = 0
    for val, w in bits_list:
        acc |= (int(val) & ((1 << w) - 1)) << nb
        nb += w
        while nb >= 7:
            out.append(acc & 127)
            acc >>= 7
            nb -= 7
    if nb > 0:
        out.append(acc & 127)
    return out


def _pack_fixed_32bit(values: np.ndarray, width: int) -> list[int]:
    """Vectorized LSB-first packer of fixed-width unsigned ints into 32-bit uints."""
    arr = np.asarray(values, dtype=np.uint64).ravel()
    if len(arr) == 0:
        return []
    total_bits = len(arr) * width
    n_words = (total_bits + 31) // 32
    out = np.zeros(n_words, dtype=np.uint32)
    bit_pos = np.arange(len(arr), dtype=np.int64) * width
    cur_w = bit_pos // 32
    cur_off = bit_pos % 32
    rem_val = arr.copy()
    rem_bits = np.full(len(arr), width, dtype=np.int64)
    for _ in range(2):
        active = rem_bits > 0
        if not np.any(active):
            break
        take = np.minimum(rem_bits[active], 32 - cur_off[active])
        take_u = take.astype(np.uint64)
        mask = (np.uint64(1) << take_u) - np.uint64(1)
        chunk = ((rem_val[active] & mask) << cur_off[active].astype(np.uint64)).astype(np.uint32)
        np.bitwise_or.at(out, cur_w[active], chunk)
        rem_val[active] >>= take_u
        rem_bits[active] -= take
        cur_w[active] += 1
        cur_off[active] = 0
    return [int(v) for v in out]


def _pack_bitstream_32bit(bits_list: list[tuple[int, int]]) -> list[int]:
    """Pack variable-width (unsigned_val, width) tuples into 32-bit uints (LSB-first)."""
    out: list[int] = []
    acc = 0
    nb = 0
    for val, w in bits_list:
        acc |= (int(val) & ((1 << w) - 1)) << nb
        nb += w
        while nb >= 32:
            out.append(acc & 0xFFFFFFFF)
            acc >>= 32
            nb -= 32
    if nb > 0:
        out.append(acc & 0xFFFFFFFF)
    return out


def _encode_face_uv(uvs_4: list[tuple[float, float]], uv_scale: int) -> list[int]:
    """Encode 4 corner pixel UVs of a quad into 6 7-bit digits (42 bits).

    Layout (LSB-first):
      bits  0..9 : u0 (10-bit = 0..1023, in 1/uv_scale pixels)
      bits 10..19: v0 (10-bit)
      bits 20..29: u2 (10-bit, opposite diagonal corner 2)
      bits 30..39: v2 (10-bit)
      bit  40    : swap (0 -> c1=(u0,v2), c3=(u2,v0); 1 -> c1=(u2,v0), c3=(u0,v2))
      bit  41    : present (1)
    """
    q = [(max(0, min(1023, int(round(u * uv_scale)))), max(0, min(1023, int(round(v * uv_scale))))) for u, v in uvs_4]
    u0, v0 = q[0]
    u1, v1 = q[1]
    u2, v2 = q[2]
    u3, v3 = q[3]
    err0 = abs(u1 - u0) + abs(v1 - v2) + abs(u3 - u2) + abs(v3 - v0)
    err1 = abs(u1 - u2) + abs(v1 - v0) + abs(u3 - u0) + abs(v3 - v2)
    swap = 1 if err1 < err0 else 0
    word = (u0 & 1023) | ((v0 & 1023) << 10) | ((u2 & 1023) << 20) | ((v2 & 1023) << 30) | (swap << 40) | (1 << 41)
    return [(word >> (7 * i)) & 127 for i in range(6)]


@dataclass(frozen=True)
class EncodedStaticModel:
    geom_digits: list[int]
    tex_digits: list[int] | None
    coord_shift: int
    uv_scale: int
    num_bones: int
    num_cubes: int
    tex_width: int
    tex_height: int
    max_vertex_error: float
    max_uv_error: float
    has_map_texture: bool


def encode_geometry(
    contract: dict[str, Any],
    tex_width: int,
    tex_height: int,
    global_bone_ids: list[int] | None = None,
) -> tuple[list[int], dict[str, Any]]:
    """Encode static bone hierarchy + compact cubes + sparse face UVs into 7-bit map digits.

    Header (20 digits, offsets relative to geomOff):
      [0..1]   numCubes
      [2..3]   numBones
      [4]      (hierarchyDepth & 63) | (compactUV ? 64 : 0)
      [5]      flags: bits 0..4 = coordShift, bit 5 = (uvScale == 2), bit 6 = sparseBones
      [6..7]   texWidth
      [8..9]   texHeight
      [10..11] texRelOffset (0 = overflow in entity.fsh)
      [12..13] cubesRelOffset
      [14..15] rotEdgesRelOffset
      [16..17] uvDirRelOffset
      [18..19] uvDataRelOffset

    Bones (starting at geomOff + 20):
      If !sparseBones (14 digits each):
        [0..1]   parent (16383 = root/-1)
        [2..7]   pivot.xyz (3 x s14)
        [8..13]  offset.xyz (3 x s14)
      If sparseBones (15 digits each, when max(global_bone_ids) < 511):
        [0..2]   (parent9 & 511) | ((globalBone & 511) << 9)   (parent9 == 511 => root/-1)
        [3..8]   pivot.xyz (3 x s14)
        [9..14]  offset.xyz (3 x s14)

    Cubes (14 digits each, starting at geomOff + cubesRelOffset):
      [0..1]   boneIdx | (isRotated ? 8192 : 0)
      [2..7]   origin.xyz (3 x s14)
      if !isRotated: [8..13] size.xyz (3 x s14)
      if isRotated:  [8..9] rotIdx (index into rotEdges table, 18 digits each: ex, ey, ez), [10..13] = 0

    UV Directory (3 digits per cube, starting at geomOff + uvDirRelOffset):
      [0..1]   baseFaceIndex (index into uvData, 5 digits per face if compactUV else 6)
      [2]      6-bit mask of non-degenerate faces (bit f = face f present)

    UV Data (5 or 6 digits per non-degenerate face, starting at geomOff + uvDataRelOffset).
    """
    bones = contract['bones']
    descriptors = contract['descriptors']
    n_bones = len(bones)
    assert len(descriptors) % 24 == 0
    n_cubes = len(descriptors) // 24
    sparse_bones = (
        global_bone_ids is not None
        and len(global_bone_ids) == n_bones
        and n_bones < 511
        and all(0 <= g < 511 for g in global_bone_ids)
    )

    names = [b['name'] for b in bones]
    parents = [names.index(b['parent']) if b.get('parent') else -1 for b in bones]
    depths: dict[int, int] = {}
    hierarchy_depth = 1
    for b in range(n_bones):
        chain = []
        cur = b
        while cur >= 0 and cur not in depths:
            chain.append(cur)
            cur = parents[cur]
        d = depths.get(cur, 0)
        for cur in reversed(chain):
            d += 1
            depths[cur] = d
            hierarchy_depth = max(hierarchy_depth, d)

    pivots = np.array([b['pivot'] for b in bones], dtype=np.float64) / 4.0
    offsets = np.array([b['offset'] for b in bones], dtype=np.float64) / 4.0

    cubes_meta = []
    max_abs = float(max(np.max(np.abs(pivots)), np.max(np.abs(offsets)), 1e-6))
    max_uv_coord = float(max(tex_width, tex_height))
    for ci in range(n_cubes):
        group = descriptors[ci * 24:(ci + 1) * 24]
        corners: dict[tuple[int, int, int], np.ndarray] = {}
        face_uvs: dict[str, list[tuple[float, float]]] = {}
        bone_idx = int(group[0]['boneIndex'])
        for d in group:
            f = d['face']
            v = int(d['vertex'])
            corners[PROBE_FACE_CORNERS[f][v]] = np.array(d['localVertex'], dtype=np.float64)
            u, vv = float(d['visualPixelUV'][0]), float(d['visualPixelUV'][1])
            max_uv_coord = max(max_uv_coord, u, vv)
            face_uvs.setdefault(f, [None] * 4)[v] = (u, vv)
        origin = corners[(0, 0, 0)]
        edge_x = corners[(1, 0, 0)] - origin
        edge_y = corners[(0, 1, 0)] - origin
        edge_z = corners[(0, 0, 1)] - origin
        is_aa = (
            abs(edge_x[1]) < 1e-6 and abs(edge_x[2]) < 1e-6
            and abs(edge_y[0]) < 1e-6 and abs(edge_y[2]) < 1e-6
            and abs(edge_z[0]) < 1e-6 and abs(edge_z[1]) < 1e-6
        )
        for vec in (origin, edge_x, edge_y, edge_z):
            max_abs = max(max_abs, float(np.max(np.abs(vec))))
        cubes_meta.append((bone_idx, origin, edge_x, edge_y, edge_z, is_aa, face_uvs))

    coord_shift = 12
    while coord_shift > 4 and max_abs * (1 << coord_shift) >= 8180.0:
        coord_shift -= 1

    uv_scale = 2 if max_uv_coord <= 510.0 else 1

    header_len = 20
    bones_digits: list[int] = []
    for bi in range(n_bones):
        if sparse_bones:
            assert global_bone_ids is not None
            p9 = 511 if parents[bi] < 0 else parents[bi]
            pg = (p9 & 511) | ((global_bone_ids[bi] & 511) << 9)
            bones_digits.extend([pg & 127, (pg >> 7) & 127, (pg >> 14) & 127])
        else:
            bones_digits.extend(_d2(16383 if parents[bi] < 0 else parents[bi]))
        for c in pivots[bi]:
            bones_digits.extend(_s14(float(c), coord_shift))
        for c in offsets[bi]:
            bones_digits.extend(_s14(float(c), coord_shift))

    cubes_digits: list[int] = []
    rot_edges_digits: list[int] = []
    rot_count = 0
    max_v_err = 0.0
    inv_scale = 1.0 / (1 << coord_shift)

    def push_s14(dst: list[int], val: float) -> None:
        nonlocal max_v_err
        q_d = _s14(val, coord_shift)
        dec = ((q_d[0] | (q_d[1] << 7)) - 8192) * inv_scale
        max_v_err = max(max_v_err, abs(dec - val))
        dst.extend(q_d)

    for bone_idx, origin, edge_x, edge_y, edge_z, is_aa, _ in cubes_meta:
        assert 0 <= bone_idx < 8192
        flag = 0 if is_aa else 8192
        cubes_digits.extend(_d2(bone_idx | flag))
        for c in origin:
            push_s14(cubes_digits, float(c))
        if is_aa:
            push_s14(cubes_digits, float(edge_x[0]))
            push_s14(cubes_digits, float(edge_y[1]))
            push_s14(cubes_digits, float(edge_z[2]))
        else:
            cubes_digits.extend(_d2(rot_count))
            cubes_digits.extend([0, 0, 0, 0])
            rot_count += 1
            for vec in (edge_x, edge_y, edge_z):
                for c in vec:
                    push_s14(rot_edges_digits, float(c))

    # Check if 5-digit compact integer UVs (u0:9, v0:9, du+128:8, dv+128:8, swap:1 = 35 bits) are exact.
    compact_uv = True
    for _, _, _, _, _, _, face_uvs in cubes_meta:
        for fname in FACE_ORDER:
            uvs4 = face_uvs[fname]
            if abs(uvs4[0][0] - uvs4[2][0]) <= 1e-6 or abs(uvs4[0][1] - uvs4[2][1]) <= 1e-6:
                continue
            u0f, v0f = uvs4[0]
            u2f, v2f = uvs4[2]
            if (
                abs(u0f - round(u0f)) > 1e-4 or abs(v0f - round(v0f)) > 1e-4
                or abs(u2f - round(u2f)) > 1e-4 or abs(v2f - round(v2f)) > 1e-4
            ):
                compact_uv = False
                break
            u0i, v0i, u2i, v2i = int(round(u0f)), int(round(v0f)), int(round(u2f)), int(round(v2f))
            du, dv = u2i - u0i, v2i - v0i
            if not (0 <= u0i <= 511 and 0 <= v0i <= 511 and -128 <= du <= 127 and -128 <= dv <= 127):
                compact_uv = False
                break
        if not compact_uv:
            break
    if compact_uv:
        uv_scale = 1

    uv_dir_digits: list[int] = []
    uv_data_digits: list[int] = []
    face_count = 0
    max_uv_err = 0.0
    for _, _, _, _, _, _, face_uvs in cubes_meta:
        uv_dir_digits.extend(_d2(face_count))
        mask = 0
        for fi, fname in enumerate(FACE_ORDER):
            uvs4 = face_uvs[fname]
            if abs(uvs4[0][0] - uvs4[2][0]) <= 1e-6 or abs(uvs4[0][1] - uvs4[2][1]) <= 1e-6:
                continue
            mask |= (1 << fi)
            if compact_uv:
                u0i, v0i = int(round(uvs4[0][0])), int(round(uvs4[0][1]))
                u2i, v2i = int(round(uvs4[2][0])), int(round(uvs4[2][1]))
                du, dv = u2i - u0i, v2i - v0i
                swap = 1 if abs(uvs4[1][0] - u2i) + abs(uvs4[1][1] - v0i) < abs(uvs4[1][0] - u0i) + abs(uvs4[1][1] - v2i) else 0
                word = u0i | (v0i << 9) | ((du + 128) << 18) | ((dv + 128) << 26) | (swap << 34)
                enc = [(word >> (7 * i)) & 127 for i in range(5)]
                rec = [(float(u0i), float(v0i)), (float(u2i), float(v0i)) if swap else (float(u0i), float(v2i)),
                       (float(u2i), float(v2i)), (float(u0i), float(v2i)) if swap else (float(u2i), float(v0i))]
            else:
                enc = _encode_face_uv(uvs4, uv_scale)
                word = sum(enc[i] << (7 * i) for i in range(6))
                u0 = (word & 1023) / uv_scale
                v0 = ((word >> 10) & 1023) / uv_scale
                u2 = ((word >> 20) & 1023) / uv_scale
                v2 = ((word >> 30) & 1023) / uv_scale
                swap = (word >> 40) & 1
                rec = [(u0, v0), (u2, v0) if swap else (u0, v2), (u2, v2), (u0, v2) if swap else (u2, v0)]
            for (ou, ov), (ru, rv) in zip(uvs4, rec):
                max_uv_err = max(max_uv_err, abs(ou - ru), abs(ov - rv))
            uv_data_digits.extend(enc)
            face_count += 1
        uv_dir_digits.append(mask)

    cubes_rel = header_len + len(bones_digits)
    rot_edges_rel = cubes_rel + len(cubes_digits)
    uv_dir_rel = rot_edges_rel + len(rot_edges_digits)
    uv_data_rel = uv_dir_rel + len(uv_dir_digits)

    hdr = (
        _d2(n_cubes)
        + _d2(n_bones)
        + [(hierarchy_depth & 63) | (64 if compact_uv else 0)]
        + [(coord_shift & 31) | (32 if uv_scale == 2 else 0) | (64 if sparse_bones else 0)]
        + _d2(tex_width)
        + _d2(tex_height)
        + _d2(0)  # patched if map texture appended
        + _d2(cubes_rel)
        + _d2(rot_edges_rel)
        + _d2(uv_dir_rel)
        + _d2(uv_data_rel)
    )
    digits = hdr + bones_digits + cubes_digits + rot_edges_digits + uv_dir_digits + uv_data_digits
    meta = dict(
        n_bones=n_bones,
        n_cubes=n_cubes,
        rot_cubes=rot_count,
        visible_faces=face_count,
        hierarchy_depth=hierarchy_depth,
        coord_shift=coord_shift,
        uv_scale=uv_scale,
        max_vertex_error=max_v_err,
        max_uv_error=max_uv_err,
        geom_digits=len(digits),
    )
    return digits, meta


def mask_image_to_used_uvs(image: Image.Image, descriptors: list[dict[str, Any]]) -> Image.Image:
    """Zero out pixels outside any cube face's exact UV rectangle so unused regions compress to 0."""
    arr = np.asarray(image.convert('RGBA')).copy()
    h, w = arr.shape[:2]
    used = np.zeros((h, w), dtype=bool)
    for start in range(0, len(descriptors), 4):
        quad = descriptors[start:start + 4]
        us = [float(d['visualPixelUV'][0]) for d in quad]
        vs = [float(d['visualPixelUV'][1]) for d in quad]
        if abs(us[0] - us[2]) <= 1e-6 or abs(vs[0] - vs[2]) <= 1e-6:
            continue
        x0 = max(0, int(math.floor(min(us))))
        x1 = min(w, int(math.ceil(max(us))))
        y0 = max(0, int(math.floor(min(vs))))
        y1 = min(h, int(math.ceil(max(vs))))
        if x1 > x0 and y1 > y0:
            used[y0:y1, x0:x1] = True
    arr[~used] = 0
    arr[arr[:, :, 3] == 0] = 0
    return Image.fromarray(arr, mode='RGBA')


@dataclass(frozen=True)
class PreparedTexture:
    width: int
    height: int
    tex_shift: int  # 0 = 1:1, 1 = 2x downscaled (shader shifts pixel >> 1)
    colors: np.ndarray  # uint32 packed R:8 | G:8 | B:8 | A4:4 (color 0 = transparent)
    bpp: int
    bw: int
    bh: int
    block_ids: np.ndarray  # uint32[bh * bw], 0 = empty, 1..n_ne = non-empty block
    block_bits: int
    block_tile_ids: np.ndarray  # uint32[n_ne * 16]
    tile_bits: int
    n1: int
    n2: int
    n4: int
    nf: int
    tile_bits_seq: list[tuple[int, int]]  # exact (val, width) stream for all 4 tile buckets
    alpha_arr: np.ndarray  # bool[height, width]


def prepare_adaptive_texture(image: Image.Image, tex_shift: int = 0, quantize_to: int = 255) -> PreparedTexture:
    """Decompose RGBA texture into 4-bucket adaptive 16x16-block / 4x4-tile representation.

    Exact 24-bit RGB + 4-bit alpha for <=256-color images; MEDIANCUT quantization only if >256 colors.
    If tex_shift > 0, downscales image by 2^tex_shift (nearest-neighbor on alpha, box/nearest on RGB).
    """
    im = image.convert('RGBA')
    if tex_shift > 0:
        scale = 1 << tex_shift
        nw = max(1, (im.width + scale - 1) // scale)
        nh = max(1, (im.height + scale - 1) // scale)
        # Preserve sharp pixel-art cutout edges: downsample RGB with BILINEAR on premultiplied alpha
        arr0 = np.asarray(im)
        # Use NEAREST for pixel art when <= 128 colors, else LANCZOS on RGB + MAX on alpha
        rgb_a = arr0.copy()
        rgb_a[rgb_a[:, :, 3] == 0] = 0
        n_raw_colors = len(np.unique(rgb_a.reshape(-1, 4), axis=0))
        if n_raw_colors <= 128:
            im = im.resize((nw, nh), Image.Resampling.NEAREST)
        else:
            # Premultiplied downsample so transparent black never bleeds into opaque edges
            a_f = (arr0[:, :, 3:4].astype(np.float32)) / 255.0
            rgb_pm = (arr0[:, :, :3].astype(np.float32) * a_f)
            # Pad to multiple of scale
            ph0 = (-arr0.shape[0]) % scale
            pw0 = (-arr0.shape[1]) % scale
            if ph0 or pw0:
                rgb_pm = np.pad(rgb_pm, ((0, ph0), (0, pw0), (0, 0)), mode='edge')
                a_f = np.pad(a_f, ((0, ph0), (0, pw0), (0, 0)), mode='edge')
            H0, W0 = rgb_pm.shape[:2]
            rgb_sum = rgb_pm.reshape(H0 // scale, scale, W0 // scale, scale, 3).sum(axis=(1, 3))
            a_sum = a_f.reshape(H0 // scale, scale, W0 // scale, scale, 1).sum(axis=(1, 3))
            a_max = a_f.reshape(H0 // scale, scale, W0 // scale, scale, 1).max(axis=(1, 3))
            rgb_out = np.where(a_sum > 1e-6, rgb_sum / np.maximum(a_sum, 1e-6), 0.0)
            out_arr = np.zeros((H0 // scale, W0 // scale, 4), dtype=np.uint8)
            out_arr[:, :, :3] = np.clip(np.round(rgb_out), 0, 255).astype(np.uint8)
            # Keep opaque if at least 25% of subpixels were opaque
            out_arr[:, :, 3] = np.where(a_sum[:, :, 0] >= 0.25 * (scale * scale), np.clip(np.round(a_max[:, :, 0] * 255.0), 1, 255).astype(np.uint8), 0)
            im = Image.fromarray(out_arr, mode='RGBA')

    arr = np.asarray(im).copy()
    h, w = arr.shape[:2]
    arr[arr[:, :, 3] == 0] = 0
    a4 = np.where(arr[:, :, 3] == 0, 0, np.maximum(1, (arr[:, :, 3].astype(np.int32) * 15 + 127) // 255))
    packed = (
        arr[:, :, 0].astype(np.uint32)
        | (arr[:, :, 1].astype(np.uint32) << 8)
        | (arr[:, :, 2].astype(np.uint32) << 16)
        | (a4.astype(np.uint32) << 24)
    )
    colors, inv = np.unique(packed.ravel(), return_inverse=True)
    if len(colors) > 256:
        opaque_mask = arr[:, :, 3] > 0
        # Build flat RGB of only opaque pixels so transparent black doesn't steal palette slots
        rgb_im = Image.fromarray(arr[:, :, :3], mode='RGB').quantize(
            colors=min(255, quantize_to), method=Image.Quantize.MEDIANCUT, dither=Image.Dither.NONE
        )
        rgb_q = np.asarray(rgb_im.convert('RGB'))
        arr_q = np.zeros_like(arr)
        arr_q[opaque_mask, :3] = rgb_q[opaque_mask]
        arr_q[opaque_mask, 3] = arr[opaque_mask, 3]
        a4 = np.where(arr_q[:, :, 3] == 0, 0, np.maximum(1, (arr_q[:, :, 3].astype(np.int32) * 15 + 127) // 255))
        packed = (
            arr_q[:, :, 0].astype(np.uint32)
            | (arr_q[:, :, 1].astype(np.uint32) << 8)
            | (arr_q[:, :, 2].astype(np.uint32) << 16)
            | (a4.astype(np.uint32) << 24)
        )
        colors, inv = np.unique(packed.ravel(), return_inverse=True)
        # If alpha variations pushed distinct RGBA colors slightly over 256, snap alpha to 15 (opaque)
        if len(colors) > 256:
            a4 = np.where(arr_q[:, :, 3] == 0, 0, 15)
            packed = (
                arr_q[:, :, 0].astype(np.uint32)
                | (arr_q[:, :, 1].astype(np.uint32) << 8)
                | (arr_q[:, :, 2].astype(np.uint32) << 16)
                | (a4.astype(np.uint32) << 24)
            )
            colors, inv = np.unique(packed.ravel(), return_inverse=True)

    if colors[0] != 0:
        colors = np.concatenate([np.array([0], dtype=np.uint32), colors])
        inv = inv + 1
    assert len(colors) <= 256

    idx = inv.reshape(h, w).astype(np.uint32)
    bpp = max(1, (len(colors) - 1).bit_length())
    ph, pw = (-h) % 16, (-w) % 16
    idx_p = np.pad(idx, ((0, ph), (0, pw)), mode='constant', constant_values=0)
    H, W = idx_p.shape
    bw, bh = W // 16, H // 16

    blocks = idx_p.reshape(bh, 16, bw, 16).transpose(0, 2, 1, 3)
    block_ids = np.zeros(bh * bw, dtype=np.uint32)
    ne_blocks: list[np.ndarray] = []
    for by in range(bh):
        for bx in range(bw):
            blk = blocks[by, bx]
            if np.any(blk != 0):
                ne_blocks.append(blk)
                block_ids[by * bw + bx] = len(ne_blocks)

    # Collect unique 4x4 tiles and classify into 4 buckets: 1-color, 2-color, 4-color, full
    raw_tiles: dict[bytes, np.ndarray] = {}
    raw_refs: list[bytes] = []
    for blk in ne_blocks:
        for ty in range(4):
            for tx in range(4):
                t = blk[ty * 4:(ty + 1) * 4, tx * 4:(tx + 1) * 4].ravel()
                key = t.tobytes()
                if key not in raw_tiles:
                    raw_tiles[key] = t
                raw_refs.append(key)

    b1: list[tuple[bytes, np.ndarray]] = []
    b2: list[tuple[bytes, np.ndarray, np.ndarray]] = []
    b4: list[tuple[bytes, np.ndarray, np.ndarray]] = []
    bf: list[tuple[bytes, np.ndarray]] = []
    for key, t in raw_tiles.items():
        u = np.unique(t)
        if len(u) <= 1:
            b1.append((key, u))
        elif len(u) <= 2:
            b2.append((key, u, t))
        elif len(u) <= 4:
            b4.append((key, u, t))
        else:
            bf.append((key, t))

    key_to_tid: dict[bytes, int] = {}
    tile_bits_seq: list[tuple[int, int]] = []
    tid = 0
    for key, u in b1:
        key_to_tid[key] = tid; tid += 1
        tile_bits_seq.append((int(u[0]), bpp))
    for key, u, t in b2:
        key_to_tid[key] = tid; tid += 1
        c0, c1 = int(u[0]), int(u[1])
        tile_bits_seq.append((c0, bpp))
        tile_bits_seq.append((c1, bpp))
        mask16 = 0
        for pi in range(16):
            if int(t[pi]) == c1:
                mask16 |= (1 << pi)
        tile_bits_seq.append((mask16, 16))
    for key, u, t in b4:
        key_to_tid[key] = tid; tid += 1
        pal4 = [int(u[i]) if i < len(u) else int(u[0]) for i in range(4)]
        for c in pal4:
            tile_bits_seq.append((c, bpp))
        lut = {pal4[i]: i for i in range(len(u))}
        mask32 = 0
        for pi in range(16):
            mask32 |= (lut[int(t[pi])] << (pi * 2))
        tile_bits_seq.append((mask32 & 0xFFFF, 16))
        tile_bits_seq.append(((mask32 >> 16) & 0xFFFF, 16))
    for key, t in bf:
        key_to_tid[key] = tid; tid += 1
        for pi in range(16):
            tile_bits_seq.append((int(t[pi]), bpp))

    block_tile_ids = np.array([key_to_tid[k] for k in raw_refs], dtype=np.uint32)
    n_ne = len(ne_blocks)
    n_ut = tid
    block_bits = max(1, n_ne.bit_length())
    tile_bits = max(1, max(1, n_ut - 1).bit_length())

    return PreparedTexture(
        width=w, height=h, tex_shift=tex_shift,
        colors=colors, bpp=bpp, bw=bw, bh=bh,
        block_ids=block_ids, block_bits=block_bits,
        block_tile_ids=block_tile_ids, tile_bits=tile_bits,
        n1=len(b1), n2=len(b2), n4=len(b4), nf=len(bf),
        tile_bits_seq=tile_bits_seq,
        alpha_arr=(arr[:, :, 3] > 0),
    )


def encode_map_texture(pt: PreparedTexture, max_digits: int) -> list[int] | None:
    """Encode a PreparedTexture into 7-bit map digits, or return None if it exceeds max_digits.

    Header (24 digits, relative to texOffset):
      [0..1]   width
      [2..3]   height
      [4]      bpp | (texShift << 4) | (opaqueOnly ? 64 : 0)
      [5]      (blockBits & 15) | ((cropBh & 7) << 4)
      [6]      (tileBits & 15)  | (((cropBh >> 3) & 7) << 4)
      [7]      cropBw
      [8..9]   palRel
      [10..11] blkRel
      [12..13] tmapRel
      [14..15] tdataRel
      [16..17] n1
      [18..19] n2
      [20..21] n4
      [22]     oxBlk
      [23]     oyBlk
    """
    if pt.block_bits > 14 or pt.tile_bits > 14 or pt.bpp > 8 or pt.bw > 127:
        return None
    if pt.n1 >= 16384 or pt.n2 >= 16384 or pt.n4 >= 16384:
        return None

    # Tight 16x16 active block bounding box (eliminates empty blocks on split chunks).
    blk_grid = pt.block_ids.reshape(pt.bh, pt.bw)
    ys, xs = np.where(blk_grid > 0)
    if len(ys) > 0:
        ox_blk, x1_blk = int(xs.min()), int(xs.max())
        oy_blk, y1_blk = int(ys.min()), int(ys.max())
        crop_bw = x1_blk - ox_blk + 1
        crop_bh = y1_blk - oy_blk + 1
        if crop_bh <= 63 and crop_bw <= 127 and ox_blk <= 127 and oy_blk <= 127:
            cropped_blks = blk_grid[oy_blk:y1_blk + 1, ox_blk:x1_blk + 1].ravel()
        else:
            ox_blk = oy_blk = 0
            crop_bw = pt.bw
            crop_bh = 0  # 0 signals full bh
            cropped_blks = pt.block_ids
    else:
        ox_blk = oy_blk = 0
        crop_bw = 1
        crop_bh = 1
        cropped_blks = np.zeros(1, dtype=np.uint32)

    # 24-bit bit-packed RGB palette when every non-zero color is fully opaque (alpha4 == 15).
    opaque_only = len(pt.colors) <= 1 or bool(np.all(((pt.colors[1:] >> 24) & 15) == 15))
    pal_est = (len(pt.colors) * 24 + 6) // 7 if opaque_only else len(pt.colors) * 4

    total_tile_bits = sum(w for _, w in pt.tile_bits_seq)
    est = (
        24
        + pal_est
        + (len(cropped_blks) * pt.block_bits + 6) // 7
        + (len(pt.block_tile_ids) * pt.tile_bits + 6) // 7
        + (total_tile_bits + 6) // 7
    )
    if est > max_digits:
        return None

    if opaque_only:
        pal_digits = _pack_fixed_7bit((pt.colors & 0xFFFFFF).astype(np.uint64), 24)
    else:
        pal_digits = []
        for c in pt.colors:
            v = int(c)
            pal_digits.extend([(v >> (7 * i)) & 127 for i in range(4)])

    blk_digits = _pack_fixed_7bit(cropped_blks, pt.block_bits)
    tmap_digits = _pack_fixed_7bit(pt.block_tile_ids, pt.tile_bits)
    tdata_digits = _pack_bitstream_7bit(pt.tile_bits_seq)

    pal_rel = 24
    blk_rel = pal_rel + len(pal_digits)
    tmap_rel = blk_rel + len(blk_digits)
    tdata_rel = tmap_rel + len(tmap_digits)
    total = tdata_rel + len(tdata_digits)
    if total > max_digits or tdata_rel >= 16384:
        return None

    hdr = (
        _d2(pt.width)
        + _d2(pt.height)
        + [
            (pt.bpp & 15) | ((pt.tex_shift & 3) << 4) | (64 if opaque_only else 0),
            (pt.block_bits & 15) | ((crop_bh & 7) << 4),
            (pt.tile_bits & 15) | (((crop_bh >> 3) & 7) << 4),
            crop_bw & 127,
        ]
        + _d2(pal_rel)
        + _d2(blk_rel)
        + _d2(tmap_rel)
        + _d2(tdata_rel)
        + _d2(pt.n1)
        + _d2(pt.n2)
        + _d2(pt.n4)
        + [ox_blk & 127, oy_blk & 127]
    )
    return hdr + pal_digits + blk_digits + tmap_digits + tdata_digits


def decode_map_texture_pixel(digits: list[int], tex_off: int, x: int, y: int) -> tuple[int, int, int, int]:
    """Reference Python decoder mirroring GLSL wseeMapStaticColor()."""
    def d2(o: int) -> int:
        return digits[o] | (digits[o + 1] << 7)

    def read_bits(base_digit: int, bit_idx: int, width: int) -> int:
        di = base_digit + bit_idx // 7
        off = bit_idx % 7
        raw = digits[di]
        if off + width > 7:
            raw |= digits[di + 1] << 7
        if off + width > 14:
            raw |= digits[di + 2] << 14
        return (raw >> off) & ((1 << width) - 1)

    w = d2(tex_off)
    h = d2(tex_off + 2)
    b4 = digits[tex_off + 4]
    bpp = b4 & 15
    tex_shift = (b4 >> 4) & 3
    opaque_only = (b4 & 64) != 0
    b5 = digits[tex_off + 5]
    b6 = digits[tex_off + 6]
    block_bits = b5 & 15
    tile_bits = b6 & 15
    crop_bh = ((b5 >> 4) & 7) | (((b6 >> 4) & 7) << 3)
    if crop_bh == 0:
        crop_bh = (h + 15) // 16
    bw = digits[tex_off + 7]
    pal_off = tex_off + d2(tex_off + 8)
    blk_off = tex_off + d2(tex_off + 10)
    tmap_off = tex_off + d2(tex_off + 12)
    tdata_off = tex_off + d2(tex_off + 14)
    n1 = d2(tex_off + 16)
    n2 = d2(tex_off + 18)
    n4 = d2(tex_off + 20)
    ox_blk = digits[tex_off + 22]
    oy_blk = digits[tex_off + 23]

    x = max(0, min(w - 1, x >> tex_shift))
    y = max(0, min(h - 1, y >> tex_shift))
    bx, by = x // 16 - ox_blk, y // 16 - oy_blk
    if bx < 0 or bx >= bw or by < 0 or by >= crop_bh:
        return (0, 0, 0, 0)
    bid = read_bits(blk_off, (by * bw + bx) * block_bits, block_bits)
    if bid == 0:
        return (0, 0, 0, 0)
    tx, ty = (x % 16) // 4, (y % 16) // 4
    tid = read_bits(tmap_off, ((bid - 1) * 16 + ty * 4 + tx) * tile_bits, tile_bits)
    pidx = (y % 4) * 4 + (x % 4)

    if tid < n1:
        cidx = read_bits(tdata_off, tid * bpp, bpp)
    elif tid < n1 + n2:
        t2 = tid - n1
        base_b = n1 * bpp + t2 * (2 * bpp + 16)
        sel = read_bits(tdata_off, base_b + 2 * bpp + pidx, 1)
        cidx = read_bits(tdata_off, base_b + sel * bpp, bpp)
    elif tid < n1 + n2 + n4:
        t4 = tid - n1 - n2
        base_b = n1 * bpp + n2 * (2 * bpp + 16) + t4 * (4 * bpp + 32)
        sel = read_bits(tdata_off, base_b + 4 * bpp + pidx * 2, 2)
        cidx = read_bits(tdata_off, base_b + sel * bpp, bpp)
    else:
        tf = tid - n1 - n2 - n4
        base_b = n1 * bpp + n2 * (2 * bpp + 16) + n4 * (4 * bpp + 32) + tf * (16 * bpp)
        cidx = read_bits(tdata_off, base_b + pidx * bpp, bpp)

    if opaque_only:
        if cidx == 0:
            return (0, 0, 0, 0)
        bpos = cidx * 24
        di = pal_off + bpos // 7
        off = bpos % 7
        raw = digits[di] | (digits[di + 1] << 7) | (digits[di + 2] << 14) | (digits[di + 3] << 21)
        if off > 4:
            raw |= digits[di + 4] << 28
        word = (raw >> off) & 0xFFFFFF
        return (word & 255, (word >> 8) & 255, (word >> 16) & 255, 255)
    po = pal_off + cidx * 4
    word = digits[po] | (digits[po + 1] << 7) | (digits[po + 2] << 14) | (digits[po + 3] << 21)
    return (word & 255, (word >> 8) & 255, (word >> 16) & 255, ((word >> 24) & 15) * 17)


def build_static_blob(
    contract: dict[str, Any],
    atlas_image: Image.Image,
    dynamic_band_bytes: int,
    prepared_texture: PreparedTexture | None = None,
    global_bone_ids: list[int] | None = None,
    capacity_bytes: int = MAP_SIZE,
) -> tuple[bytes, EncodedStaticModel, PreparedTexture]:
    """Build row-aligned map-palette static_geometry.bin bytes to place at dynamic_band_bytes..capacity_bytes-1."""
    if dynamic_band_bytes % MAP_WIDTH != 0 or not (0 < dynamic_band_bytes < capacity_bytes <= MAP_SIZE):
        raise ValueError(f'Invalid dynamic_band_bytes: {dynamic_band_bytes}')
    available = capacity_bytes - dynamic_band_bytes
    tex_w, tex_h = atlas_image.size

    geom_digits, gmeta = encode_geometry(contract, tex_w, tex_h, global_bone_ids=global_bone_ids)
    if len(geom_digits) > available:
        raise ValueError(
            f"Model {contract['model_id']} static geometry ({len(geom_digits)} digits) "
            f"exceeds available map space ({available} digits with dynamic_band_bytes={dynamic_band_bytes})"
        )

    if prepared_texture is None:
        masked = mask_image_to_used_uvs(atlas_image, contract['descriptors'])
        prepared_texture = prepare_adaptive_texture(masked)

    remaining = available - len(geom_digits)
    tex_digits = encode_map_texture(prepared_texture, remaining)
    full_digits = list(geom_digits)
    if tex_digits is not None:
        tex_rel = len(geom_digits)
        full_digits[10:12] = _d2(tex_rel)
        full_digits.extend(tex_digits)

    pad = (-len(full_digits)) % MAP_WIDTH
    if pad:
        full_digits.extend([0] * pad)
    pal_ids = palette_ids()
    encoded_bytes = bytes(pal_ids[d] for d in full_digits)

    info = EncodedStaticModel(
        geom_digits=geom_digits,
        tex_digits=tex_digits,
        coord_shift=gmeta['coord_shift'],
        uv_scale=gmeta['uv_scale'],
        num_bones=gmeta['n_bones'],
        num_cubes=gmeta['n_cubes'],
        tex_width=tex_w,
        tex_height=tex_h,
        max_vertex_error=gmeta['max_vertex_error'],
        max_uv_error=gmeta['max_uv_error'],
        has_map_texture=tex_digits is not None,
    )
    return encoded_bytes, info, prepared_texture
