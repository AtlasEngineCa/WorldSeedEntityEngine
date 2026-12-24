"""Unit tests for map-resident static geometry & 4-bucket adaptive texture encoding."""
from __future__ import annotations

import math
import re
import unittest
from pathlib import Path

import numpy as np
from PIL import Image

import map_resident_data as mrd

CARRIER_DISPLAY = Path(__file__).parent.parent / 'src/main/java/ca/atlasengine/multipart/animationpack/GpuCarrierDisplay.java'


def _synthetic_contract() -> dict:
    """Two-bone model with 1 axis-aligned cube and 1 rotated cube, including 1 degenerate face."""
    bones = [
        {'name': 'root', 'parent': None, 'pivot': [0.0, 0.0, 0.0], 'offset': [0.0, 0.0, 0.0], 'probes': [[0.0, 0.0, 0.0]]},
        {'name': 'arm', 'parent': 'root', 'pivot': [4.0, 8.0, 0.0], 'offset': [1.0, 2.0, -1.0], 'probes': [[4.0, 8.0, 0.0]]},
    ]
    descriptors = []

    def add_cube(bone_idx: int, origin, ex, ey, ez, skip_face: str | None = None):
        o = np.array(origin, dtype=float)
        vx, vy, vz = np.array(ex, dtype=float), np.array(ey, dtype=float), np.array(ez, dtype=float)
        for fi, fname in enumerate(mrd.FACE_ORDER):
            if fname == skip_face:
                uvs = [(0.0, 0.0), (0.0, 0.0), (0.0, 0.0), (0.0, 0.0)]
            else:
                u0, v0 = float(fi * 8), float(bone_idx * 16)
                u2, v2 = u0 + 8.0, v0 + 8.0
                uvs = [(u0, v0), (u0, v2), (u2, v2), (u2, v0)]
            for vi, (cx, cy, cz) in enumerate(mrd.PROBE_FACE_CORNERS[fname]):
                pt = o + cx * vx + cy * vy + cz * vz
                descriptors.append({
                    'boneIndex': bone_idx,
                    'face': fname,
                    'vertex': vi,
                    'localVertex': pt.tolist(),
                    'visualPixelUV': list(uvs[vi]),
                })

    add_cube(0, [-0.5, 0.0, -0.5], [1.0, 0.0, 0.0], [0.0, 1.5, 0.0], [0.0, 0.0, 1.0], skip_face='down')
    add_cube(1, [0.25, 1.0, 0.0], [0.7, 0.3, 0.0], [-0.3, 0.7, 0.0], [0.0, 0.0, 0.5])
    return {'model_id': 'synthetic_test', 'bones': bones, 'descriptors': descriptors}


def _synthetic_texture() -> Image.Image:
    """64x64 RGBA texture exercising all 4 tile buckets (1, 2, 4, and >4 colors) plus transparency."""
    arr = np.zeros((64, 64, 4), dtype=np.uint8)
    # 1-color solid tile at (0..3, 0..3)
    arr[0:4, 0:4] = [200, 40, 20, 255]
    # 2-color checkerboard tile at (4..7, 0..3)
    for y in range(4):
        for x in range(4, 8):
            arr[y, x] = [10, 220, 50, 255] if (x + y) % 2 == 0 else [30, 80, 240, 255]
    # 4-color tile at (8..11, 0..3)
    pal4 = [[255, 0, 0, 255], [0, 255, 0, 255], [0, 0, 255, 255], [255, 255, 0, 128]]
    for y in range(4):
        for x in range(8, 12):
            arr[y, x] = pal4[(x + y) % 4]
    # >4-color full tile at (12..15, 0..3) with 12 distinct colors
    for y in range(4):
        for x in range(12, 16):
            idx = y * 4 + (x - 12)
            arr[y, x] = [idx * 15 + 10, 250 - idx * 12, (idx * 37) % 255, 255 if idx != 0 else 0]
    # Second block with semi-transparent pixels at (16..23, 16..23)
    arr[16:24, 16:24] = [123, 45, 67, 255]
    return Image.fromarray(arr, mode='RGBA')


class MapResidentDataTest(unittest.TestCase):
    def test_geometry_encoding_axis_aligned_and_rotated(self) -> None:
        contract = _synthetic_contract()
        digits, meta = mrd.encode_geometry(contract, 64, 64)
        self.assertEqual(meta['n_bones'], 2)
        self.assertEqual(meta['n_cubes'], 2)
        self.assertEqual(meta['rot_cubes'], 1)
        self.assertEqual(meta['visible_faces'], 11)  # 12 faces minus 1 degenerate down face
        self.assertEqual(meta['hierarchy_depth'], 2)
        self.assertLess(meta['max_vertex_error'], 0.001)
        self.assertEqual(meta['max_uv_error'], 0.0)
        self.assertTrue(all(0 <= d < 128 for d in digits))

    def test_adaptive_4_bucket_map_round_trip(self) -> None:
        im = _synthetic_texture()
        pt = mrd.prepare_adaptive_texture(im, tex_shift=0)
        # All 4 tile buckets must be exercised!
        self.assertGreater(pt.n1, 0)
        self.assertGreater(pt.n2, 0)
        self.assertGreater(pt.n4, 0)
        self.assertGreater(pt.nf, 0)

        map_digits = mrd.encode_map_texture(pt, max_digits=8192)
        self.assertIsNotNone(map_digits)
        assert map_digits is not None

        arr = np.asarray(im)
        for y in range(64):
            for x in range(64):
                pr, pg, pb, pa = [int(v) for v in arr[y, x]]
                mr, mg, mb, ma = mrd.decode_map_texture_pixel(map_digits, 0, x, y)
                if pa == 0:
                    self.assertEqual(ma, 0)
                else:
                    self.assertEqual((mr, mg, mb), (pr, pg, pb))
                    self.assertGreater(ma, 0)

    def test_build_static_blob_row_aligned_and_palette_mapped(self) -> None:
        contract = _synthetic_contract()
        im = _synthetic_texture()
        blob, info, _ = mrd.build_static_blob(contract, im, dynamic_band_bytes=4096)
        self.assertEqual(len(blob) % 128, 0)
        self.assertLessEqual(4096 + len(blob), mrd.MAP_SIZE)
        self.assertTrue(info.has_map_texture)
        pal_set = set(mrd.palette_ids())
        self.assertTrue(all(b in pal_set for b in blob))

    def test_tex_shift_downscale_preserves_dimensions_and_decodes(self) -> None:
        im = _synthetic_texture()
        pt = mrd.prepare_adaptive_texture(im, tex_shift=1)
        self.assertEqual(pt.width, 32)
        self.assertEqual(pt.height, 32)
        self.assertEqual(pt.tex_shift, 1)
        r, g, b, a = mrd.decode_map_texture_pixel(mrd.encode_map_texture(pt, max_digits=8192), 0, 1, 1)
        self.assertEqual((r, g, b), (200, 40, 20))
        self.assertGreater(a, 0)

    def test_zero_downscale_partition_splits_large_texture_losslessly(self) -> None:
        import map_resident_bundle as mrb

        # Build a 128x128 high-entropy texture from a 128-color palette across 16 cubes (32x32 UV patch each)
        # so it is 100% lossless in the palette yet too large for a single map's static tail.
        rng = np.random.default_rng(12345)
        palette = rng.integers(10, 250, size=(128, 3), dtype=np.uint8)
        idx_map = rng.integers(0, 128, size=(128, 128))
        arr = np.zeros((128, 128, 4), dtype=np.uint8)
        arr[:, :, :3] = palette[idx_map]
        arr[:, :, 3] = 255
        im = Image.fromarray(arr, mode='RGBA')

        bones = [{'name': 'root', 'parent': None, 'pivot': [0.0, 0.0, 0.0], 'offset': [0.0, 0.0, 0.0], 'probes': [[0.0, 0.0, 0.0]]}]
        descriptors = []
        for idx in range(16):
            gx, gy = (idx % 4) * 32, (idx // 4) * 32
            for fi, fname in enumerate(mrd.FACE_ORDER):
                u0, v0 = float(gx), float(gy)
                u2, v2 = float(gx + 32), float(gy + 32)
                uvs = [(u0, v0), (u0, v2), (u2, v2), (u2, v0)]
                for vi, (cx, cy, cz) in enumerate(mrd.PROBE_FACE_CORNERS[fname]):
                    descriptors.append({
                        'boneIndex': 0,
                        'face': fname,
                        'vertex': vi,
                        'localVertex': [float(idx + cx), float(cy), float(cz)],
                        'visualPixelUV': list(uvs[vi]),
                    })
        contract = {'model_id': 'big_noisy_test', 'bones': bones, 'descriptors': descriptors}

        band_bytes = 8192
        chunks = mrb._partition_zero_downscale(contract, im, band_bytes)
        self.assertGreaterEqual(len(chunks), 2, 'Large noisy model must split across >= 2 maps')
        total_descs = sum(len(descs) for _, _, descs in chunks)
        self.assertEqual(total_descs, len(descriptors))

        # Every chunk must fit in MAP_SIZE, have tex_shift == 0, and decode every used pixel bit-exact!
        inv_pal = {pid: idx for idx, pid in enumerate(mrd.palette_ids())}
        for blob, copies, sub_descs in chunks:
            self.assertGreaterEqual(copies, 1)
            self.assertLessEqual(band_bytes + len(blob), mrd.MAP_SIZE)
            digits = [inv_pal[b] for b in blob]
            tex_off = digits[10] | (digits[11] << 7)
            self.assertGreater(tex_off, 0)
            tex_shift = (digits[tex_off + 4] >> 4) & 3
            self.assertEqual(tex_shift, 0, 'Zero-downscale mode must never set tex_shift > 0')
            # Opaque-only 24-bit palette flag must be active for this fully opaque texture
            self.assertNotEqual(digits[tex_off + 4] & 64, 0)
            # Spot-check pixels inside each cube's UV patch in this chunk
            for ci in range(0, len(sub_descs), 24):
                u0 = int(sub_descs[ci]['visualPixelUV'][0])
                v0 = int(sub_descs[ci]['visualPixelUV'][1])
                for dy in (0, 15, 31):
                    for dx in (0, 15, 31):
                        r, g, b, a = mrd.decode_map_texture_pixel(digits, tex_off, u0 + dx, v0 + dy)
                        pr, pg, pb, pa = [int(v) for v in arr[v0 + dy, u0 + dx]]
                        self.assertEqual((r, g, b), (pr, pg, pb))
                        self.assertGreater(a, 0)

    def test_sparse_bone_table_and_compact_5_digit_uvs(self) -> None:
        contract = _synthetic_contract()
        digits, meta = mrd.encode_geometry(contract, 64, 64, global_bone_ids=[5, 42])
        self.assertNotEqual(digits[4] & 64, 0, 'Integer UVs <= 511 must use 5-digit compact UVs')
        self.assertNotEqual(digits[5] & 64, 0, 'global_bone_ids must set sparse_bones flag')
        self.assertEqual(meta['max_uv_error'], 0.0)
        # Verify packed parent + globalBone in first two 15-digit bone records
        pg0 = digits[20] | (digits[21] << 7) | (digits[22] << 14)
        self.assertEqual(pg0 & 511, 511)       # root parent = -1 (511)
        self.assertEqual((pg0 >> 9) & 511, 5)  # global bone 5
        pg1 = digits[35] | (digits[36] << 7) | (digits[37] << 14)
        self.assertEqual(pg1 & 511, 0)          # parent = local bone 0
        self.assertEqual((pg1 >> 9) & 511, 42)  # global bone 42

    def test_only_big_crowds_in_the_default_tier_get_the_tip(self) -> None:
        import map_resident_bundle as mrb
        def model(name, channels, chunks, shader=False):
            return dict(model_id=name, channels=channels, chunks=[None] * chunks, half_map=False,
                        shader_chunks=[1] if shader else [])
        self.assertEqual(mrb.crowds_outside_shaders([
            model('dragon', 200, 3), model('boss', 32, 5), model('zombie', 1024, 1, shader=True)]), ['dragon'])

    def test_default_channels_is_64_and_carrier_warning_threshold(self) -> None:
        import inspect
        import map_resident_bundle as mrb
        sig = inspect.signature(mrb.build)
        self.assertEqual(sig.parameters['channels'].default, 64)
        self.assertEqual(mrb.CARRIER_PIECE_WARN_THRESHOLD, 100000)

    @unittest.skipUnless((Path(__file__).parent / 'vanilla-26.4/assets').is_dir(), "Minecraft's shaders are not extracted")
    def test_shader_model_4way_band_empty_block_and_split_tables(self) -> None:
        import map_resident_bundle as mrb
        # Small shader-compiled rigs (<=28 bones) must fit in <=4,096 B so 4 instances share one map.
        for nb in (7, 18, 20, 28):
            slot, band, _ = mrb._choose_smooth_band(nb, shader_model=True)
            self.assertEqual(slot, 512)
            self.assertLessEqual(band, 4096, f'{nb}-bone shader model band {band} must fit 4-way quarter map')
        # A rig whose pose needs more gets the next size of slot, whatever its number of bones.
        for need, expected in ((512, 512), (513, 768), (769, 1152), (1153, 1408)):
            self.assertEqual(mrb._choose_smooth_band(28, True, need)[0], expected)
        self.assertGreaterEqual(mrb._choose_smooth_band(28, True, 1153)[1], 5 * 2048 + 1280)
        # Large rigs (>85 bones) keep 5 legacy 2,048 B slots so multi-tick lookahead never stalls.
        _, big_band, _ = mrb._choose_smooth_band(104, shader_model=True)
        self.assertGreaterEqual(big_band, 5 * 2048 + 1280)
        # Empty texture digits must still emit a valid non-empty GLSL uvec4 array.
        empty_block = mrb._shader_data_block([], 'fsh', const=False, guarded=False)
        self.assertIn('uvec4(0u,0u,0u,0u)', empty_block)
        # Verify text.vsh checks all 4 quarter rows (0, 32, 64, 96) for 4-way shared maps.
        # Build a minimal model dict for _generate_shaders.
        fake_model = dict(
            id=1, model_id='test.bbmodel', scale=1.0, band_bytes=3968, dense_slot_bytes=512,
            appearance_offset=3968, glow_offset=3840, root_track=2560, hierarchy_depth=4,
            shader_chunks=[(0, 0, 0)], copies=1, overflow_rgb_base=0, overflow_alpha_base=0,
        )
        shaders = mrb._generate_shaders([fake_model], [], [], max_copies=1, cubic_base=0, playback_lag=3, has_emotes=False, vsh_data_len=32)
        # A glowing shader-compiled chunk can have more copies than the cubic base: they must not be shifted.
        paired = mrb._generate_shaders([fake_model], [], [], max_copies=9, cubic_base=2, playback_lag=3, has_emotes=False, vsh_data_len=32)
        for stage in ('entity.vsh', 'rendertype_outline.vsh'):
            self.assertIn('bool cubic=bundleCopyBase>=2;', paired[stage])
            self.assertIn('if(!cubic && outlineCanonical>=144)', paired[stage])
            # The clock glides along a chord of the circle; the guard must let one through that began several glides late.
            glide = int(re.search(r'GLIDE=(\d+)', CARRIER_DISPLAY.read_text()).group(1))
            guard = float(re.search(r'if\(radius<([0-9.]+) \|\|', shaders[stage]).group(1))
            self.assertLess(guard, 4096 * math.cos(math.pi * 4 * glide / 1024))
        for row in (0, 32, 64, 96):
            self.assertIn(f'ivec2(0,{row})', shaders['text.vsh'])
            self.assertIn(f'ivec2(1,{row})', shaders['text.vsh'])
        self.assertIn('const ivec3 wseeShaderChunks[]', shaders['entity.vsh'])
        self.assertIn('bundleTexBase', shaders['entity.vsh'])
        self.assertIn(f'{mrb.SHADER_DATA_BASE + 32}+bundleTexBase', shaders['rendertype_outline.vsh'])
        self.assertIn(f'{mrb.SHADER_DATA_BASE}+bundleTexBase', shaders['entity.vsh'])


if __name__ == '__main__':
    unittest.main()
