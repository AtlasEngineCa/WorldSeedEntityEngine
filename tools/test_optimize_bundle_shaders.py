import re
import unittest

import numpy as np

import optimize_bundle_shaders as opt


def _parse_uvec4_array(glsl: str, name: str) -> list[int]:
    m = re.search(rf'const uvec4 {re.escape(name)}\[\]=uvec4\[\]\(([^;]+)\);', glsl)
    assert m is not None, f'missing array {name}'
    return [int(x) for x in re.findall(r'(\d+)u', m.group(1))]


def _read_bits(words: list[int], idx: int, bits: int) -> int:
    mask = (1 << bits) - 1
    if 32 % bits == 0:
        per = 32 // bits
        w = idx // per
        sh = (idx % per) * bits
        return (words[w] >> sh) & mask
    bit = idx * bits
    w = bit >> 5
    sh = bit & 31
    lo = words[w] >> sh
    if sh + bits <= 32:
        return lo & mask
    return (lo | (words[w + 1] << (32 - sh))) & mask


def _eval_encoded_texture(glsl: str, mid: int, h: int, w: int) -> np.ndarray:
    p = f'g{mid}_'
    out = np.zeros((h, w, 4), dtype=np.uint8)
    if f'{p}wseeTileRgb' in glsl:
        tids = _parse_uvec4_array(glsl, f'{p}wseeTileIds')
        rgbs = _parse_uvec4_array(glsl, f'{p}wseeTileRgb')
        m_slot = re.search(r'uint slot=\(px\.y>>(\d+)u\)\*(\d+)u\+\(px\.x>>\1u\);', glsl)
        ts_shift, cols = int(m_slot.group(1)), int(m_slot.group(2))
        ts_mask = (1 << ts_shift) - 1
        m_tb = re.search(r'uint _tileb=uint\(slot\)\*(\d+)u|&(\d+)u;\n\s*uint entry=', glsl)
        if m_tb.group(1):
            tbits = int(m_tb.group(1))
        else:
            tbits = int(m_tb.group(2)).bit_length()
        for y in range(h):
            for x in range(w):
                slot = (y >> ts_shift) * cols + (x >> ts_shift)
                tile = _read_bits(tids, slot, tbits)
                entry = (tile << (ts_shift * 2)) | ((y & ts_mask) << ts_shift) | (x & ts_mask)
                b = entry * 3
                wi, sh = b >> 2, (b & 3) << 3
                lo = rgbs[wi]
                rgb = (lo >> sh) if sh <= 8 else ((lo >> sh) | (rgbs[wi + 1] << (32 - sh)))
                out[y, x] = [rgb & 255, (rgb >> 8) & 255, (rgb >> 16) & 255, 255]
        return out

    tids = _parse_uvec4_array(glsl, f'{p}wseeTileIds')
    tcols = _parse_uvec4_array(glsl, f'{p}wseeTileColors')
    pal = _parse_uvec4_array(glsl, f'{p}wseePalette')
    sparse = f'{p}wseeBlockIds' in glsl
    if sparse:
        bids = _parse_uvec4_array(glsl, f'{p}wseeBlockIds')
        bw = int(re.search(r'uint bslot=\(px\.y>>3u\)\*(\d+)u', glsl).group(1))
        k_blocks = int(re.search(r'if\(bid==(\d+)u\)return vec4\(0\.0\);', glsl).group(1))
        m_bb = re.search(r'uint _bidb=uint\(bslot\)\*(\d+)u|uint bid=.*?&(\d+)u;', glsl)
        bbits = int(m_bb.group(1)) if m_bb.group(1) else int(m_bb.group(2)).bit_length()
        ts_shift, ts_mask, cols = 1, 1, 0
    else:
        m_slot = re.search(r'uint slot=\(px\.y>>(\d+)u\)\*(\d+)u\+\(px\.x>>\1u\);', glsl)
        ts_shift, cols = int(m_slot.group(1)), int(m_slot.group(2))
        ts_mask = (1 << ts_shift) - 1
    m_tb = re.search(r'uint _tileb=uint\(slot\)\*(\d+)u|uint tile=.*?&(\d+)u;', glsl)
    tbits = int(m_tb.group(1)) if m_tb.group(1) else int(m_tb.group(2)).bit_length()
    m_cb = re.search(r'uint _colorb=uint\(entry\)\*(\d+)u|uint color=.*?&(\d+)u;', glsl)
    cbits = int(m_cb.group(1)) if m_cb.group(1) else int(m_cb.group(2)).bit_length()
    for y in range(h):
        for x in range(w):
            if sparse:
                bid = _read_bits(bids, (y >> 3) * bw + (x >> 3), bbits)
                if bid == k_blocks:
                    continue
                slot = (bid << 4) | ((y & 6) << 1) | ((x & 6) >> 1)
            else:
                slot = (y >> ts_shift) * cols + (x >> ts_shift)
            tile = _read_bits(tids, slot, tbits)
            entry = (tile << (ts_shift * 2)) | ((y & ts_mask) << ts_shift) | (x & ts_mask)
            color = _read_bits(tcols, entry, cbits)
            rgba = pal[color]
            out[y, x] = [rgba & 255, (rgba >> 8) & 255, (rgba >> 16) & 255, (rgba >> 24) & 255]
    return out


class OptimizeBundleShadersTest(unittest.TestCase):
    def test_strip_dead_tables_removes_unused_carrier_and_outline_arrays(self):
        src = (
            'const uvec4 g1_carrierNormalTags[]=uvec4[](uvec4(0u,0u,0u,0u));\n'
            'const uvec4 g1_carrierFaceVertices[]=uvec4[](uvec4(0u,0u,0u,0u));\n'
            'int g1_carrierVertex(){return -1;}\n'
            'const uvec4 g1_outlinePackedFaces[]=uvec4[](uvec4(1u,2u,3u,4u));\n'
            'int g1_outlinePackedFaceVertex(int identity,int face){return -1;}\n'
            'int g1_outlineCornerVertex(int identity){return 0;}\n'
            'int g1_outlineFaceVertex(int identity,int face){return 0;}\n'
            'const vec3 shared_outlineNormals[]=vec3[](vec3(1,0,0));\n'
            'int g1_outlineVertex(inout vec3 position){\n'
            '#ifdef WSEE_OUTLINE_PASS\n'
            '    return g1_outlineCornerVertex(0);\n'
            '#else\n'
            '    return g1_outlineFaceVertex(0,0);\n'
            '#endif\n'
            '}\n'
        )
        entity = opt._strip_dead_tables(src, outline=False)
        self.assertNotIn('carrierNormalTags', entity)
        self.assertNotIn('carrierFaceVertices', entity)
        self.assertNotIn('carrierVertex', entity)
        self.assertNotIn('outlineCornerVertex', entity)
        self.assertIn('outlinePackedFaces', entity)
        self.assertIn('outlineFaceVertex', entity)

        outline = opt._strip_dead_tables(src, outline=True)
        self.assertNotIn('carrierNormalTags', outline)
        self.assertNotIn('outlinePackedFaces', outline)
        self.assertNotIn('outlineFaceVertex', outline)
        self.assertNotIn('shared_outlineNormals', outline)
        self.assertIn('outlineCornerVertex', outline)

    def test_optimize_digit_uses_bit_ops(self):
        import json
        from pathlib import Path
        from map_palette_decoder import shader_palette_decoder
        rgba = json.loads((Path(__file__).parent / 'protocol' / 'map_palette.json').read_text())['rgba']
        src = shader_palette_decoder(rgba).replace('mapTexture', 'Sampler0')
        plain, banded = opt._optimize_digit(src), opt._optimize_digit(src, banded=True)
        for out in (plain, banded):
            self.assertIn('ivec2(px&127,px>>7)', out)
            self.assertIn('int d2(int at)', out)
            self.assertIn('int d3(int at)', out)
        self.assertNotIn('mapBandBase', plain)
        self.assertIn('int px=mapBandBase+index;', banded)

    def test_digits_are_exact_in_single_precision(self):
        import json
        import re
        from pathlib import Path
        from map_palette_decoder import shader_palette_decoder
        palette = json.loads((Path(__file__).parent / 'protocol' / 'map_palette.json').read_text())
        self.assertEqual(len(set(palette['ids'])), 128)
        weights = [np.float32(v) for v in re.search(r'vec4\(([^)]*)\)', shader_palette_decoder(palette['rgba']))[1].split(',')]
        for digit, color in enumerate(palette['rgba']):
            # The step to the next digit has to stay far away, whatever order a card adds in.
            total = sum(np.float32(c) / np.float32(255) * w for c, w in zip(color, weights))
            self.assertEqual(int(total) & 127, digit)
            self.assertGreater(min(total % 1, 1 - total % 1), 1e-4)
        self.assertEqual(int(sum(0 * w for w in weights)) & 127, 0)

    def test_pack_bitstream_exact_for_all_bit_widths(self):
        rng = np.random.default_rng(42)
        for bits in range(1, 17):
            vals = rng.integers(0, 1 << bits, size=137).tolist()
            words = opt._pack_bitstream(vals, bits)
            for i, expected in enumerate(vals):
                self.assertEqual(_read_bits(words, i, bits), expected, f'bits={bits} i={i}')

    def test_encode_model_texture_all_three_modes_are_bit_exact(self):
        rng = np.random.default_rng(7)
        # 1. Opaque high-color image -> selects direct 24-bit RGB mode (no palette!)
        hi = rng.integers(0, 256, size=(64, 64, 4), dtype=np.uint8)
        hi[:, :, 3] = 255
        used = np.ones((64, 64), dtype=bool)
        glsl, _, _ = opt._encode_model_texture(1, hi, used)
        self.assertIn('g1_wseeTileRgb', glsl)
        self.assertNotIn('g1_wseePalette', glsl)
        np.testing.assert_array_equal(_eval_encoded_texture(glsl, 1, 64, 64), hi)

        # 2. Sparse low-color large image -> selects sparse 8x8 block mode!
        pal = rng.integers(1, 255, size=(32, 4), dtype=np.uint8)
        sparse_img = np.zeros((128, 256, 4), dtype=np.uint8)
        sparse_used = np.zeros((128, 256), dtype=bool)
        sparse_used[8:48, 16:96] = True
        sparse_img[8:48, 16:96] = pal[rng.integers(0, 32, size=(40, 80))]
        glsl2, _, _ = opt._encode_model_texture(3, sparse_img, sparse_used)
        self.assertIn('g3_wseeBlockIds', glsl2)
        decoded2 = _eval_encoded_texture(glsl2, 3, 128, 256)
        np.testing.assert_array_equal(decoded2[sparse_used], sparse_img[sparse_used])

        # 3. Small dense low-color image with alpha -> selects dense palette mode!
        small_img = pal[rng.integers(0, 20, size=(32, 64))]
        small_img[0:4, 0:4, 3] = 0
        small_used = np.ones((32, 64), dtype=bool)
        glsl3, _, _ = opt._encode_model_texture(2, small_img, small_used)
        self.assertIn('g2_wseePalette', glsl3)
        np.testing.assert_array_equal(_eval_encoded_texture(glsl3, 2, 32, 64), small_img)

    def test_compact_vertex_tables_shrinks_packed_faces_and_uvs(self):
        # Build 1 carrier copy (72 corners * 6 faces = 432 u16 entries) with 1 model face on cface 0
        entries = [0xFFFF] * 432
        # cface 0 uses local corners 0->1, 1->2, 4->0, 5->3 for model face 7 (verts 28..31)
        for lc, qc in ((0, 1), (1, 2), (4, 0), (5, 3)):
            entries[(0 * 72 + 0 * 8 + lc) * 6 + 0] = 7 * 4 + qc
        words = [entries[i] | (entries[i + 1] << 16) for i in range(0, 432, 2)]
        src = (
            f'const uvec4 g1_outlinePackedFaces[]=uvec4[]({opt._pack_uvec4_words(words)});\n'
            'int g1_outlinePackedFaceVertex(int identity,int face){return -1;}\n'
            'const uvec4 g2_mapPackedUV[]=uvec4[](uvec4(10u,20u,30u,40u),uvec4(32778u,32788u,32798u,32808u));\n'
            'vec3 g2_mapVertexUV(int vertex){uint v=g2_mapPackedUV[vertex/4][vertex%4];'
            'return vec3(float(v&255u)/1.0,float((v>>8u)&127u)/1.0,float(v>>15u));}\n'
            '    vec3 floatUv=mapVertexUV(vertex);int face=int(floatUv.z);\n'
        )
        ev = opt._compact_vertex_tables(src, outline=False)
        self.assertIn('copy*54+(rem>>3)*6+face', ev)
        self.assertIn('g2_mapPackedUV[vertex>>3][(vertex>>1)&3]', ev)
        ov = opt._compact_vertex_tables(src, outline=True)
        self.assertNotIn('g2_mapPackedUV', ov)
        self.assertIn('int face=(vertex>>2)%6;', ov)

    def test_optimize_map_pose_uses_dynamic_slot_loop_bounds_and_no_local_arrays(self):
        # Local int[14] arrays (`sSpan[14]/sStart[14]/sDelay[14]`) and constant-bound
        # `for(int slot=0;slot<14;slot++)` balloon Mesa ANV compile RAM (~22 GB) and trigger
        # an Intel DG2/Arc i915 GPU hang when Minecraft executes the Outline render pass.
        stub = (
            'int d2(int at){return 0;}\n'
            'int bundleRootTrack=0;\n'
            'bool mapRootAt(int w,float p){return true;}\n'
            'bool mapPose(inout vec3 position,inout vec3 normal,out vec2 uv){\n'
            '    int f=digit(31)==38?1:0;\n'
            '    if(radius<4094.5 || radius>4096.02)clock=committedEndLocal;\n'
            '    if(clock<(float(latestCommit-clockBase)-4.0)){}\n'
            '    return true;\n'
            '}\n'
        )
        for outline in (False, True):
            out = opt._optimize_map_pose(stub, outline=outline, banded=True)
            self.assertNotIn('slot<14', out)
            self.assertNotIn('sSpan[14]', out)
            self.assertIn('bundleRootTrack+1273', out)
            self.assertIn('for(int slot=0;slot<activeSlots;slot++){', out)
            self.assertIn('max(0.0,(float(latestCommit-clockBase)-4.0))', out)
            if not outline:
                self.assertIn('if(!paired || dot(normal,position+faceRef+opposite)<0.0)return false;', out)
                self.assertNotIn('if(dot(normal,position)>0.0)return false;', out)
                self.assertNotIn('normal/scale', out)
                self.assertIn('scale.y*scale.z,scale.z*scale.x,scale.x*scale.y', out)

    def test_map_resident_shader_uses_face_uniform_backface_and_wrap_safe_floor(self):
        import map_resident_bundle as mrb
        model = dict(
            id=1, model_id='test.bbmodel', band_bytes=8192, root_track=6144,
            glow_offset=7424, appearance_offset=7552, dense_slot_bytes=1152,
            overflow_rgb_base=0, overflow_alpha_base=0, scale=1.0,
        )
        src = mrb._build_universal_vertex_functions([model], max_copies=1, playback_lag=3, outline=False)
        self.assertIn('if(!mapPaired || dot(normal,position+faceRef+opposite)<0.0)return false;', src)
        self.assertNotIn('if(dot(normal,position)>0.0)return false;', src)
        self.assertNotIn('normal/scale', src)
        self.assertIn('scale.y*scale.z,scale.z*scale.x,scale.x*scale.y', src)
        self.assertIn('max(0.0,(float(latestCommit-clockBase)-4.0))', src)

    def test_compact_native_expressions_exact_match(self):
        src = (
            'float g3_nativeExpression(int id,float animTime){\n'
            'if(id==0)return -((sin(radians((((animTime*90.0)*1.0)+30.0)))*0.05));\n'
            'if(id==1)return -((-(10.0)-(sin(radians(((animTime*90.0)*0.7)))*-(6.0))));\n'
            'if(id==2)return (5.0+(sin(radians(((animTime*90.0)*2.0)))*0.2));\n'
            'if(id==3)return (6.0*((sin(radians(((((animTime*90.0)*4.0)*2.0)-120.0)))*1.0)+1.0));\n'
            'if(id==4)return (0.0-((animTime*90.0)*1.5));\n'
            'return 0.0;}\n'
        )
        out = opt._compact_native_expressions(src)
        self.assertIn('const vec4 g3_exprParams[]=vec4[](', out)
        self.assertIn('if(id==4)return (0.0-((animTime*90.0)*1.5));', out)
        self.assertNotIn('if(id==0)', out)
        self.assertNotIn('if(id==3)', out)

    def test_compact_root_decoders_preserves_offsets(self):
        import native_lookahead_shader as nls
        sample = nls.FUNCTIONS
        out = opt._compact_root_decoders(sample)
        self.assertIn('int n20=bundleBones>0?20:0;', out)
        self.assertIn('int n8=bundleBones>0?8:0;', out)
        self.assertIn('int n3=bundleBones>0?3:0;', out)
        self.assertIn(f'int at=bundleRootTrack+{nls.ANALYTIC_ROOT_OFFSET};', out)
        self.assertNotIn('mapValue(at+62)', out)


if __name__ == '__main__':
    unittest.main()
