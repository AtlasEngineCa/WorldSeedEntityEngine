"""Flatten multi-model bundled GLSL shaders into single shared flat arrays.

Instead of emitting N separate per-model arrays (g1_mapCubes..gN_mapCubes) and N-way
if(nativeGeometry==k) dispatch chains across 9 functions, concatenates every model's
static geometry/topology/UV/texture tables into unified flat arrays indexed via a single
O(1) per-model metadata table in selectNativeGeometry().

Benefits:
- 4-model packs: eliminates ~120 dynamic branches/vertex inside the bone hierarchy loop.
- 100-200+ model packs: collapses thousands of separate Private arrays and duplicated
  functions down to ~15 flat arrays and 1 shared function each, cutting shaderc/Vulkan
  compile RAM and time by an order of magnitude.
"""
from __future__ import annotations

import re


def _pack_uvec4_words(words: list[int]) -> str:
    if not words:
        return 'uvec4(0u)'
    padded = list(words) + [0] * ((-len(words)) % 4)
    return ','.join(
        f'uvec4({padded[i]}u,{padded[i + 1]}u,{padded[i + 2]}u,{padded[i + 3]}u)'
        for i in range(0, len(padded), 4)
    )


def _extract_uvec4_words(body: str) -> list[int]:
    return [int(x) for x in re.findall(r'(\d+)u', body)]


def _extract_fn_spans(source: str, pattern: re.Pattern[str]) -> list[tuple[int, int, re.Match[str]]]:
    """Find balanced-brace function spans starting at each regex match."""
    spans: list[tuple[int, int, re.Match[str]]] = []
    for m in pattern.finditer(source):
        open_idx = source.index('{', m.start())
        depth = 1
        i = open_idx + 1
        n = len(source)
        while depth and i < n:
            c = source[i]
            if c == '{':
                depth += 1
            elif c == '}':
                depth -= 1
            i += 1
        if i < n and source[i] == '\n':
            i += 1
        spans.append((m.start(), i, m))
    return spans


def _remove_spans(source: str, spans: list[tuple[int, int]]) -> str:
    if not spans:
        return source
    spans = sorted(spans)
    out: list[str] = []
    cursor = 0
    for s, e in spans:
        if s > cursor:
            out.append(source[cursor:s])
        if e > cursor:
            cursor = e
    out.append(source[cursor:])
    return ''.join(out)


def _parse_select_native_geometry(source: str):
    """Parse selectNativeGeometry() per-model metadata lines and return (span, models_meta)."""
    m_sel = re.search(r'bool selectNativeGeometry\(\)\{', source)
    if not m_sel:
        return None
    open_idx = source.index('{', m_sel.start())
    depth = 1
    i = open_idx + 1
    while depth and i < len(source):
        if source[i] == '{':
            depth += 1
        elif source[i] == '}':
            depth -= 1
        i += 1
    if i < len(source) and source[i] == '\n':
        i += 1
    body = source[m_sel.start():i]
    line_pat = re.compile(
        r'if\(nativeGeometry==(\d+)\)\{'
        r'bundleVertices=(\d+);bundleBones=(\d+);bundleDepth=(\d+);'
        r'bundleAppearance=(\d+);bundleGlow=(\d+);bundleHistoryEnd=(\d+);'
        r'bundleRootTrack=(\d+);bundleDenseStride=(\d+);bundleScale=([^;]+);'
        r'bundleTextureSize=vec2\(([^,]+),([^)]+)\);return true;\}'
    )
    meta: dict[int, dict] = {}
    for m in line_pat.finditer(body):
        mid = int(m.group(1))
        meta[mid] = dict(
            vertices=int(m.group(2)),
            bones=int(m.group(3)),
            depth=int(m.group(4)),
            appearance=int(m.group(5)),
            glow=int(m.group(6)),
            historyEnd=int(m.group(7)),
            rootTrack=int(m.group(8)),
            denseStride=int(m.group(9)),
            scale=m.group(10),
            texW=m.group(11),
            texH=m.group(12),
        )
    if not meta:
        return None
    return (m_sel.start(), i), meta


def _switch_dispatch_only(source: str) -> str:
    """For large bundles (>10k vertices): keep per-model Private arrays small, convert dispatch to O(1) switch()."""
    # Collapse mapCornersAt when all models share shared_mapCorners.
    mc = _extract_fn_spans(source, re.compile(r'^ivec4 mapCornersAt\(int i\)\{', re.M))
    if len(mc) == 1 and 'shared_mapCorners[i]' in source[mc[0][0]:mc[0][1]] and '_mapCorners[' not in source[mc[0][0]:mc[0][1]]:
        source = source[:mc[0][0]] + 'ivec4 mapCornersAt(int i){return shared_mapCorners[i];}\n' + source[mc[0][1]:]
    # Convert every simple `if(nativeGeometry==k)return ...;` dispatch wrapper to switch(nativeGeometry).
    for sig in (
        r'^int mapParentsAt\(int i\)\{',
        r'^vec3 mapPivotsAt\(int i\)\{',
        r'^vec3 mapOffsetsAt\(int i\)\{',
        r'^vec4 mapCubesAt\(int i\)\{',
        r'^vec3 mapVertexUV\(int vertex\)\{',
        r'^float nativeExpression\(int id,float animTime\)\{',
        r'^int outlineVertex\(inout vec3 position\)\{',
    ):
        found = _extract_fn_spans(source, re.compile(sig, re.M))
        if len(found) != 1:
            continue
        s, e, _ = found[0]
        fn = source[s:e]
        if 'if(nativeGeometry==' not in fn:
            continue
        open_b = fn.index('{')
        head = fn[:open_b + 1]
        body = fn[open_b + 1:fn.rindex('}')].strip()
        cases = re.sub(r'if\(nativeGeometry==(\d+)\)', r'case \1:', body)
        # Turn trailing `return ...;` into `default:return ...;`
        # (The chain may be on one line, so the return is found by what precedes it, not by a newline.)
        last_ret = re.search(r'(?<=[;}])\s*(return\b[^;{}]*;)\s*\Z', cases)
        if last_ret is not None:
            cases = cases[:last_ret.start()] + '\ndefault:' + last_ret.group(1)
        source = source[:s] + head + '\nswitch(nativeGeometry){\n' + cases + '\n}}\n' + source[e:]
    return source


def flatten_vertex_shader(source: str, outline: bool) -> str:
    """Flatten per-model vertex arrays, outline helpers, UV decoders and selectNativeGeometry."""
    parsed = _parse_select_native_geometry(source)
    if parsed is None:
        return source
    sel_span, meta = parsed
    mids = sorted(meta)
    if len(mids) < 2 or mids != list(range(1, len(mids) + 1)):
        return source
    n_models = len(mids)
    # Vulkan drivers (NVIDIA libnvidia-glcore and Intel Mesa ANV) compile single Private arrays
    if n_models < 12:
        return source
    if sum(d['vertices'] for d in meta.values()) > 1_500:
        return _switch_dispatch_only(source)

    # Verify all models have expected flat-compatible tables before modifying anything.
    remove_spans: list[tuple[int, int]] = []

    # 1. Collect per-model array declarations.
    def collect_arrays(regex: str) -> dict[int, tuple[int, int, str]]:
        res: dict[int, tuple[int, int, str]] = {}
        for m in re.finditer(regex, source, re.M):
            res[int(m.group(1))] = (m.start(), m.end(), m.group(2))
        return res

    parents_arr = collect_arrays(r'^const int g(\d+)_mapParents\[\]=int\[\]\(([^;]+)\);\n')
    pivots_arr = collect_arrays(r'^const vec3 g(\d+)_mapPivots\[\]=\s*vec3\[\]\(([^;]+)\);\n')
    offsets_arr = collect_arrays(r'^const vec3 g(\d+)_mapOffsets\[\]=\s*vec3\[\]\(([^;]+)\);\n')
    cubes_arr = collect_arrays(r'^const vec4 g(\d+)_mapCubes\[\]=\s*vec4\[\]\(([^;]+)\);\n')
    ctopo_arr = collect_arrays(r'^const uvec4 g(\d+)_outlineCubeTopology\[\]=uvec4\[\]\(([^;]+)\);\n')
    ltopo_arr = collect_arrays(r'^const uvec4 g(\d+)_outlineLocalTopology\[\]=uvec4\[\]\(([^;]+)\);\n')
    pface_arr = collect_arrays(r'^const uvec4 g(\d+)_outlinePackedFaces\[\]=uvec4\[\]\(([^;]+)\);\n') if not outline else {}

    for table in (parents_arr, pivots_arr, offsets_arr, cubes_arr, ltopo_arr):
        if len(table) != n_models:
            return source
    if not outline and len(pface_arr) != n_models:
        return source

    # 2. Extract per-model outline helper parameters & verify structure.
    id_spans = _extract_fn_spans(source, re.compile(r'^int g(\d+)_outlineIdentity\(inout vec3 position, float anchorY\)\{', re.M))
    lv_spans = _extract_fn_spans(source, re.compile(r'^int g(\d+)_outlineLocalVertex\(int identity,int offset\)\{', re.M))
    ay_spans = _extract_fn_spans(source, re.compile(r'^float g(\d+)_outlineAnchorY\(\)\{', re.M))
    ov_spans = _extract_fn_spans(source, re.compile(r'^int g(\d+)_outlineVertex\(inout vec3 position\)\{', re.M))
    pf_spans = _extract_fn_spans(source, re.compile(r'^int g(\d+)_outlinePackedFaceVertex\(int identity,int face\)\{', re.M)) if not outline else []
    fv_spans = _extract_fn_spans(source, re.compile(r'^int g(\d+)_outlineFaceVertex\(int identity,int face\)\{', re.M)) if not outline else []
    cv_spans = _extract_fn_spans(source, re.compile(r'^int g(\d+)_outlineCornerVertex\(int identity\)\{', re.M)) if outline else []

    if len(id_spans) != n_models or len(lv_spans) != n_models or len(ay_spans) != n_models or len(ov_spans) != n_models:
        return source
    if not outline and (len(pf_spans) != n_models or len(fv_spans) != n_models):
        return source
    if outline and len(cv_spans) != n_models:
        return source

    copy_limits: dict[int, int] = {}
    packed_limits: dict[int, int] = {}
    local_counts: dict[int, int] = {}
    for s, e, m in id_spans:
        mid = int(m.group(1))
        mc = re.search(r'if\(copy<0 \|\| copy>=(\d+)\)return -1;', source[s:e])
        if not mc:
            return source
        copy_limits[mid] = int(mc.group(1))
    for s, e, m in lv_spans:
        mid = int(m.group(1))
        body = source[s:e]
        mp = re.search(r'identity-=(\d+);', body)
        ml = re.search(r'if\(identity<0 \|\| identity>=(\d+)\)return -1;', body)
        if not ml:
            return source
        packed_limits[mid] = int(mp.group(1)) if mp else 0
        local_counts[mid] = int(ml.group(1))

    merged_lut = [0xFFFFFFFF] * 6
    lut_num_pat = re.compile(r'(\d+)u')
    for s, e, m in pf_spans:
        ml = re.search(r'uint lut=([^;]+);', source[s:e])
        if not ml:
            return source
        nums = [int(x) for x in lut_num_pat.findall(ml.group(1))]
        if len(nums) != 6:
            return source
        for f in range(6):
            if nums[f] == 0xFFFFFFFF:
                continue
            if merged_lut[f] == 0xFFFFFFFF:
                merged_lut[f] = nums[f]
            elif merged_lut[f] != nums[f]:
                return source
    shared_lut_expr = (
        f'face==0?{merged_lut[0]}u:(face==1?{merged_lut[1]}u:(face==2?{merged_lut[2]}u:'
        f'(face==3?{merged_lut[3]}u:(face==4?{merged_lut[4]}u:{merged_lut[5]}u))))'
    ) if not outline else ''
    # 3. Collect per-model compact mapPackedUV (2x16b) in entity.vsh.
    packed_uv_info: dict[int, tuple[int, int, list[int], int, int, int, str, str]] = {}
    if not outline:
        puv_pat = re.compile(
            r'^const uvec4 g(\d+)_mapPackedUV\[\]=uvec4\[\]\(([^;]+)\);\n'
            r'vec3 g\1_mapVertexUV\(int vertex\)\{'
            r'uint v=\(g\1_mapPackedUV\[vertex>>3\]\[\(vertex>>1\)&3\]>>uint\(\(vertex&1\)\*16\)\)&65535u;'
            r'return vec3\(float\(v&(\d+)u\)([^,]*),float\(\(v>>(\d+)u\)&(\d+)u\)([^,]*),float\(\(vertex>>2\)%6\)\);\}\n',
            re.M,
        )
        for m in puv_pat.finditer(source):
            mid = int(m.group(1))
            words = _extract_uvec4_words(m.group(2))
            umask = int(m.group(3))
            inv_u_expr = m.group(4)
            inv_u = inv_u_expr[1:] if inv_u_expr.startswith('*') else '1.0'
            vshift = int(m.group(5))
            vmask = int(m.group(6))
            inv_v_expr = m.group(7)
            inv_v = inv_v_expr[1:] if inv_v_expr.startswith('*') else '1.0'
            packed_uv_info[mid] = (m.start(), m.end(), words, umask, vshift, vmask, inv_u, inv_v)

    # 4. Build concatenated flat arrays and per-model offsets.
    flat_parents: list[str] = []
    flat_pivots: list[str] = []
    flat_offsets: list[str] = []
    flat_cubes: list[str] = []
    flat_ctopo: list[int] = []
    flat_ltopo: list[int] = []
    ltopo_dedup: dict[tuple[int, ...], int] = {}
    flat_pfaces: list[int] = []
    flat_puv: list[int] = []

    bone_base: dict[int, int] = {}
    cube_base: dict[int, int] = {}
    ctopo_base: dict[int, int] = {}
    ltopo_base: dict[int, int] = {}
    pface_base: dict[int, int] = {}
    puv_base: dict[int, int] = {}

    for mid in mids:
        bone_base[mid] = len(flat_parents)
        p_vals = [x.strip() for x in parents_arr[mid][2].split(',') if x.strip()]
        flat_parents.extend(p_vals)
        flat_pivots.append(pivots_arr[mid][2])
        flat_offsets.append(offsets_arr[mid][2])

        cube_base[mid] = len(flat_cubes) * 4 if False else sum(c.count('vec4(') for c in flat_cubes)
        flat_cubes.append(cubes_arr[mid][2])

        if mid in ctopo_arr:
            ctopo_base[mid] = len(flat_ctopo)
            flat_ctopo.extend(_extract_uvec4_words(ctopo_arr[mid][2]))
        else:
            ctopo_base[mid] = -1

        lw = tuple(_extract_uvec4_words(ltopo_arr[mid][2]))
        if lw in ltopo_dedup:
            ltopo_base[mid] = ltopo_dedup[lw]
        else:
            ltopo_base[mid] = len(flat_ltopo)
            ltopo_dedup[lw] = ltopo_base[mid]
            flat_ltopo.extend(lw)

        if not outline:
            # Packed faces use 16-bit half-words; align each model on a uint boundary (2 half-words).
            pface_base[mid] = len(flat_pfaces) * 2
            flat_pfaces.extend(_extract_uvec4_words(pface_arr[mid][2]))

            if mid in packed_uv_info:
                puv_base[mid] = len(flat_puv) * 2
                flat_puv.extend(packed_uv_info[mid][2])
            else:
                puv_base[mid] = -1

    # Recompute exact cube_base in O(N) instead of O(N^2).
    cube_base.clear()
    c_off = 0
    for mid, chunk in zip(mids, flat_cubes):
        cube_base[mid] = c_off
        c_off += chunk.count('vec4(')

    # 5. Collect all spans to remove.
    for mid in mids:
        for tbl in (parents_arr, pivots_arr, offsets_arr, cubes_arr, ltopo_arr):
            remove_spans.append((tbl[mid][0], tbl[mid][1]))
        if mid in ctopo_arr:
            remove_spans.append((ctopo_arr[mid][0], ctopo_arr[mid][1]))
        if not outline:
            remove_spans.append((pface_arr[mid][0], pface_arr[mid][1]))
            if mid in packed_uv_info:
                remove_spans.append((packed_uv_info[mid][0], packed_uv_info[mid][1]))

    for span_list in (id_spans, lv_spans, ay_spans, ov_spans, pf_spans, fv_spans, cv_spans):
        for s, e, _ in span_list:
            remove_spans.append((s, e))

    for m in re.finditer(r'^int g\d+_outlineCanonical=-1;\n', source, re.M):
        remove_spans.append((m.start(), m.end()))

    # Remove old dispatch wrappers that we are replacing with O(1) flat versions.
    wrapper_pats = [
        r'^int mapParentsAt\(int i\)\{',
        r'^vec3 mapPivotsAt\(int i\)\{',
        r'^vec3 mapOffsetsAt\(int i\)\{',
        r'^vec4 mapCubesAt\(int i\)\{',
        r'^int outlineVertex\(inout vec3 position\)\{',
    ]
    if not outline:
        wrapper_pats.append(r'^vec3 mapVertexUV\(int vertex\)\{')
    for wp in wrapper_pats:
        found = _extract_fn_spans(source, re.compile(wp, re.M))
        if len(found) != 1:
            return source
        remove_spans.append((found[0][0], found[0][1]))

    # Remove old outlineCanonical declaration right before old outlineVertex wrapper if present.
    m_oc = re.search(r'^int outlineCanonical=-1;\n', source, re.M)
    if m_oc:
        remove_spans.append((m_oc.start(), m_oc.end()))

    # Also collapse mapCornersAt(int i) when all models share shared_mapCorners.
    mc_wrapper = _extract_fn_spans(source, re.compile(r'^ivec4 mapCornersAt\(int i\)\{', re.M))
    collapse_corners = False
    if len(mc_wrapper) == 1 and 'shared_mapCorners[i]' in source[mc_wrapper[0][0]:mc_wrapper[0][1]] and '_mapCorners[' not in source[mc_wrapper[0][0]:mc_wrapper[0][1]]:
        remove_spans.append((mc_wrapper[0][0], mc_wrapper[0][1]))
        collapse_corners = True

    # Also optimize nativeExpression(int id,float animTime) -> switch with only non-empty models!
    ne_wrapper = _extract_fn_spans(source, re.compile(r'^float nativeExpression\(int id,float animTime\)\{', re.M))
    ne_models = _extract_fn_spans(source, re.compile(r'^float g(\d+)_nativeExpression\(int id,float animTime\)\{', re.M))
    non_empty_expr_mids: list[int] = []
    if len(ne_wrapper) == 1 and len(ne_models) == n_models:
        remove_spans.append((ne_wrapper[0][0], ne_wrapper[0][1]))
        for s, e, m in ne_models:
            mid = int(m.group(1))
            body = source[s:e]
            inner = body[body.index('{') + 1:body.rindex('}')].strip()
            if inner == 'return 0.0;':
                remove_spans.append((s, e))
            else:
                non_empty_expr_mids.append(mid)
    else:
        ne_wrapper = []

    # 6. Build unified flat tables & O(1) selectNativeGeometry + shared helpers.
    m0 = ['ivec4(0)']
    m1 = ['ivec4(0)']
    m2 = ['ivec4(0)']
    m3 = ['ivec4(0)']
    mf = ['vec3(1.0)']
    uvm = ['ivec4(-1,0,0,0)']
    uvs = ['vec2(1.0)']
    for mid in mids:
        d = meta[mid]
        m0.append(f'ivec4({d["vertices"]},{d["bones"]},{d["depth"]},{d["appearance"]})')
        m1.append(f'ivec4({d["glow"]},{d["historyEnd"]},{d["rootTrack"]},{d["denseStride"]})')
        m2.append(f'ivec4({bone_base[mid]},{cube_base[mid]},{copy_limits[mid]},{packed_limits[mid]})')
        m3.append(f'ivec4({local_counts[mid]},{ctopo_base[mid]},{ltopo_base[mid]},{pface_base.get(mid, 0)})')
        mf.append(f'vec3({d["scale"]},{d["texW"]},{d["texH"]})')
        if not outline:
            if mid in packed_uv_info:
                _, _, _, umask, vshift, vmask, inv_u, inv_v = packed_uv_info[mid]
                uvm.append(f'ivec4({puv_base[mid]},{umask},{vshift},{vmask})')
                uvs.append(f'vec2({inv_u},{inv_v})')
            else:
                uvm.append('ivec4(-1,0,0,0)')
                uvs.append('vec2(1.0)')

    decls = [
        'int bundleBoneBase=0,bundleCubeBase=0,bundleCopyLimit=0,bundlePackedLimit=0,bundleLocalCount=0,bundleCubeTopoBase=0,bundleLocalTopoBase=0,bundleFaceBase=0;\n',
        f'const ivec4 bundleMeta0[]=ivec4[]({",".join(m0)});\n',
        f'const ivec4 bundleMeta1[]=ivec4[]({",".join(m1)});\n',
        f'const ivec4 bundleMeta2[]=ivec4[]({",".join(m2)});\n',
        f'const ivec4 bundleMeta3[]=ivec4[]({",".join(m3)});\n',
        f'const vec3 bundleMetaF[]=vec3[]({",".join(mf)});\n',
        f'const int bundleParents[]=int[]({",".join(flat_parents)});\n',
        f'const vec3 bundlePivots[]=vec3[]({",".join(flat_pivots)});\n',
        f'const vec3 bundleOffsets[]=vec3[]({",".join(flat_offsets)});\n',
        f'const vec4 bundleCubes[]=vec4[]({",".join(flat_cubes)});\n',
        f'const uvec4 bundleCubeTopo[]=uvec4[]({_pack_uvec4_words(flat_ctopo)});\n',
        f'const uvec4 bundleLocalTopo[]=uvec4[]({_pack_uvec4_words(flat_ltopo)});\n',
    ]
    if not outline:
        decls.append(f'const uvec4 bundlePackedFaces[]=uvec4[]({_pack_uvec4_words(flat_pfaces)});\n')
        decls.append('int bundleUvBase=-1,bundleUvUMask=0,bundleUvVShift=0,bundleUvVMask=0;vec2 bundleUvScale=vec2(1.0);\n')
        decls.append(f'const ivec4 bundleUvMeta[]=ivec4[]({",".join(uvm)});\n')
        decls.append(f'const vec2 bundleUvScaleTbl[]=vec2[]({",".join(uvs)});\n')
        if flat_puv:
            decls.append(f'const uvec4 bundlePackedUV[]=uvec4[]({_pack_uvec4_words(flat_puv)});\n')

    uv_load = (
        'ivec4 um=bundleUvMeta[nativeGeometry];bundleUvBase=um.x;bundleUvUMask=um.y;bundleUvVShift=um.z;bundleUvVMask=um.w;'
        'bundleUvScale=bundleUvScaleTbl[nativeGeometry];'
    ) if not outline else ''

    select_fn = (
        'bool selectNativeGeometry(){nativeGeometry=digit(2)|(digit(3)<<7);\n'
        f'if(nativeGeometry<1 || nativeGeometry>{n_models})return false;\n'
        'ivec4 a=bundleMeta0[nativeGeometry],b=bundleMeta1[nativeGeometry],c=bundleMeta2[nativeGeometry],d=bundleMeta3[nativeGeometry];\n'
        'vec3 f=bundleMetaF[nativeGeometry];\n'
        'bundleVertices=a.x;bundleBones=a.y;bundleDepth=a.z;bundleAppearance=a.w;\n'
        'bundleGlow=b.x;bundleHistoryEnd=b.y;bundleRootTrack=b.z;bundleDenseStride=b.w;\n'
        'bundleBoneBase=c.x;bundleCubeBase=c.y;bundleCopyLimit=c.z;bundlePackedLimit=c.w;\n'
        'bundleLocalCount=d.x;bundleCubeTopoBase=d.y;bundleLocalTopoBase=d.z;bundleFaceBase=d.w;\n'
        f'bundleScale=f.x;bundleTextureSize=f.yz;{uv_load}return true;}}\n'
    )

    lookups = (
        'int mapParentsAt(int i){return bundleParents[bundleBoneBase+i];}\n'
        'vec3 mapPivotsAt(int i){return bundlePivots[bundleBoneBase+i];}\n'
        'vec3 mapOffsetsAt(int i){return bundleOffsets[bundleBoneBase+i];}\n'
        'vec4 mapCubesAt(int i){return bundleCubes[bundleCubeBase+i];}\n'
        + ('ivec4 mapCornersAt(int i){return shared_mapCorners[i];}\n' if collapse_corners else '')
    )

    # Shared outline helpers (one copy for the entire bundle!).
    shared_outline = '''int outlineCanonical=-1;
float outlineAnchorY(){
    int value=digit(4)|(digit(5)<<7)|(digit(6)<<14);
    return float(value-1048576)/512.0-float(CameraBlockPos.y)+CameraOffset.y;
}
int outlineIdentity(inout vec3 position, float anchorY){
    float height=position.y-anchorY;
    int copy=int(floor(height/4.0));
    if(copy<0 || copy>=bundleCopyLimit)return -1;
    height-=float(copy)*4.0+1.0;
    ivec2 uv=ivec2(round(UV0*64.0));
    if(any(lessThan(uv,ivec2(0))) || any(greaterThan(uv,ivec2(64))))return -1;
    int key=uv.x+65*uv.y;
    int hashKey=((key*377)^(key>>9))&511;uint hashWord=shared_outlineDirectory[hashKey>>2][hashKey&3];uint directory=(hashWord>>10u)==uint(key+1)?hashWord&1023u:0u;
    int count=int(directory&3u),start=int(directory>>2u),found=-1;
    float best=.04;
    for(int i=0;i<3;i++){
        if(i>=count)break;
        vec2 candidate=shared_outlineCandidate[start+i];
        float error=abs(height-candidate.y);
        if(error<best){best=error;found=int(candidate.x);}
    }
    if(found<0)return -1;
    position.y=anchorY;
    return copy*72+found;
}
int outlineLocalVertex(int identity,int offset){
    identity-=bundlePackedLimit;
    if(identity<0 || identity>=bundleLocalCount)return -1;
    int cube=identity>>3;
    int pattern=0;
    if(bundleCubeTopoBase>=0){int cidx=bundleCubeTopoBase+cube;pattern=int(bundleCubeTopo[cidx>>2][cidx&3]);}
    int at=pattern*56+offset,word=bundleLocalTopoBase+(at>>2);
    uint local=(bundleLocalTopo[word>>2][word&3]>>uint((at&3)*8))&255u;
    return local==0u?-1:cube*24+int(local)-1;
}
'''
    if outline:
        shared_outline += '''int outlineVertex(inout vec3 position){
    outlineCanonical=outlineIdentity(position,outlineAnchorY());
    if(outlineCanonical<0)return -1;
    return outlineLocalVertex(outlineCanonical,outlineCanonical&7);
}
'''
    else:
        shared_outline += f'''int outlinePackedFaceVertex(int identity,int face){{
    if(identity<0 || identity>=bundlePackedLimit || face<0 || face>=6)return -1;
    int copy=identity/72,rem=identity-copy*72;
    uint lut={shared_lut_expr};
    uint qc=(lut>>uint((rem&7)*4))&15u;
    if(qc>3u)return -1;
    int cf=bundleFaceBase+copy*54+(rem>>3)*6+face;
    uint mf=(bundlePackedFaces[cf>>3][(cf>>1)&3]>>uint((cf&1)*16))&65535u;
    return mf==65535u?-1:(int(mf&32767u)<<2)+int(qc)+int(mf&32768u);
}}
int outlineVertex(inout vec3 position){{
    outlineCanonical=outlineIdentity(position,outlineAnchorY());
    if(outlineCanonical<0)return -1;
    int face=-1;float best=.95;
    for(int i=0;i<6;i++){{float score=dot(normalize(Normal),shared_outlineNormals[i]);if(score>best){{best=score;face=i;}}}}
    if(face<0)return -1;
    if(outlineCanonical<bundlePackedLimit)return outlinePackedFaceVertex(outlineCanonical,face);
    return outlineLocalVertex(outlineCanonical,8+(outlineCanonical&7)*6+face);
}}
'''

    uv_wrapper = ''
    if not outline:
        fallback_mids = [mid for mid in mids if mid not in packed_uv_info]
        if fallback_mids:
            fb_cases = ''.join(f'case {mid}:return g{mid}_mapVertexUV(vertex);' for mid in fallback_mids)
            fb_code = f'switch(nativeGeometry){{{fb_cases}default:return vec3(0);}}'
        else:
            fb_code = 'return vec3(0);'
        if flat_puv:
            uv_wrapper = (
                'vec3 mapVertexUV(int vertex){\n'
                '    if(bundleUvBase>=0){\n'
                '        int idx=bundleUvBase+vertex;\n'
                '        uint v=(bundlePackedUV[idx>>3][(idx>>1)&3]>>uint((idx&1)*16))&65535u;\n'
                '        return vec3(float(v&uint(bundleUvUMask))*bundleUvScale.x,'
                'float((v>>uint(bundleUvVShift))&uint(bundleUvVMask))*bundleUvScale.y,float((vertex>>2)%6));\n'
                '    }\n'
                f'    {fb_code}\n'
                '}\n'
            )
        else:
            uv_wrapper = f'vec3 mapVertexUV(int vertex){{{fb_code}}}\n'

    expr_wrapper = ''
    if ne_wrapper:
        if non_empty_expr_mids:
            cases = ''.join(f'case {mid}:return g{mid}_nativeExpression(id,animTime);' for mid in non_empty_expr_mids)
            expr_wrapper = f'float nativeExpression(int id,float animTime){{switch(nativeGeometry){{{cases}default:return 0.0;}}}}\n'
        else:
            expr_wrapper = 'float nativeExpression(int id,float animTime){return 0.0;}\n'

    # Insert unified definitions at the exact position of the old selectNativeGeometry(),
    # and place wrappers after any remaining per-model functions (e.g. g*_nativeExpression / float UV).
    # Note: mapVertexUV / nativeExpression call remaining g*_ helpers, so put those at the end of
    # the geometry section (right before float mapValue()!), while putting flat arrays + selectNativeGeometry
    # at sel_span.
    remove_spans.append(sel_span)

    # First replace sel_span with a sentinel, remove all spans, then insert flat block & wrappers!
    sel_marker = '// __FLAT_VERTEX_SEL__\n'
    # Adjust: remove sel_span from remove_spans and replace it directly after removing other spans.
    other_spans = [sp for sp in remove_spans if sp != sel_span]
    # Replace sel_span via span list by tracking offsets cleanly.
    tagged: list[tuple[int, int, str]] = [(s, e, '') for s, e in other_spans]
    tagged.append((sel_span[0], sel_span[1], sel_marker))
    tagged.sort(key=lambda x: x[0])
    parts: list[str] = []
    cursor = 0
    for s, e, rep in tagged:
        if s > cursor:
            parts.append(source[cursor:s])
        parts.append(rep)
        if e > cursor:
            cursor = e
    parts.append(source[cursor:])
    merged = ''.join(parts)

    # Put flat arrays + selectNativeGeometry + lookups + shared_outline at sel_marker,
    # and uv_wrapper + expr_wrapper right before `float mapValue(` so any remaining g*_ helpers are in scope.
    top_block = ''.join(decls) + select_fn + lookups
    merged = merged.replace(sel_marker, top_block, 1)
    anchor_str = 'float mapValue('
    if anchor_str not in merged:
        return source
    merged = merged.replace(anchor_str, shared_outline + uv_wrapper + expr_wrapper + anchor_str, 1)
    return merged
