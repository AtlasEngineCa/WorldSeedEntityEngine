#!/usr/bin/env python3
"""Combine compatible outline GPU packs into one vanilla shader/pose decoder.

Each input is an isolated build_gpu_native_outline_pack output. Bone indices,
expression IDs, carrier topology and retained history stay local to each model.
Only the static geometry/texture lookup changes; no motion samples are refitted.
"""
import argparse
import copy
import difflib
import json
import math
import re
import shutil
import sys
import tempfile
import zipfile
from pathlib import Path
from PIL import Image
from native_map_layout import NativeMapLayout
from carrier_directory import compact_outline_directory
from vanilla_shaders import finalize
import player_emote_shader
from private_tables import const_tables, private_tables
from chunk_tables import chunk_tables
from merge_models import merge_models
import native_lookahead_shader
import optimize_bundle_shaders
import map_resident_bundle
from pose_size import checked_pose_bytes

SHADERS = Path('assets/minecraft/shaders/core')
CAPABILITIES = ('native_progress', 'native_outline', 'native_bone_glow', 'native_root',
                'compact_native_pose', 'sparse_native_pose', 'bounded_native_pose',
                'indexed_native_pose', 'packed_native_samples', 'shared_native_channels',
                'piecewise_native_pose', 'piecewise_header_table', 'native_fractional_steps',
                'native_committed_floor_ticks', 'native_playback_lag_ticks', 'native_orbit_clock', 'native_integer_steps', 'palette_ids')


def replace(source, old, new):
    if old not in source:
        raise ValueError('Unrecognized shader contract: ' + old[:100])
    return source.replace(old, new)


def namespace(source, prefix):
    # Declarations at column zero are generated globals/functions. Locals may
    # also match; renaming these consistently within this block is harmless.
    names = set(re.findall(r'^(?:const\s+)?(?:[biu]?vec[234]|mat[234]|int|uint|float|bool)\s+(\w+)\s*(?=[\[(=;])', source, re.M))
    return re.sub(r'\b(?:' + '|'.join(sorted(names, key=len, reverse=True)) + r')\b',
                  lambda m: prefix + m[0], source)


def function_span(source, signature):
    start = source.index(signature)
    opening = source.index('{', start)
    depth = 1
    end = opening + 1
    while depth:
        depth += (source[end] == '{') - (source[end] == '}')
        end += 1
    return start, end


def dispatch(models, result, name, arguments, call, fallback):
    return f'{result} {name}({arguments}){{\n' + ''.join(
        f'if(nativeGeometry=={m["id"]})return g{m["id"]}_{call};\n' for m in models
    ) + f'return {fallback};}}\n'


def parameters(models):
    declarations = ('int bundleVertices=0,bundleBones=0,bundleDepth=0,bundleAppearance=0,bundleGlow=0,bundleHistoryEnd=0,bundleRootTrack=0,bundleDenseStride=1152;\n'
                    'float bundleScale=1.0;vec2 bundleTextureSize=vec2(1);\n')
    code = 'bool selectNativeGeometry(){nativeGeometry=digit(2)|(digit(3)<<7);\n'
    for m in models:
        manifest = m['manifest']; count = len(manifest['bones'])
        # Match NativeBoneGlow/RuntimePoseTransport, including small-rig inline appearance.
        band_bytes = m.get('band_bytes', 16384)
        dense_stride = m.get('dense_slot_bytes', 1152)
        layout = NativeMapLayout.for_bones(count, band_bytes=band_bytes)
        legacy_layout = NativeMapLayout.for_bones(count)
        appearance = layout.appearance_offset
        glow = layout.glow_offset if manifest.get('native_bone_glow') else 0
        history = glow if manifest.get('native_bone_glow') else appearance
        legacy_history = manifest.get('native_bone_glow_offset', 0) if manifest.get('native_bone_glow') else legacy_layout.appearance_offset
        # The root track takes the last rows of the history area (NativePoseStream.rootTrack).
        # m['history'] / m['glow'] keep the single-model values: vertex_model matches them in the source text.
        m.update(shader_appearance=legacy_layout.shader_appearance_offset, glow=manifest.get('native_bone_glow_offset', 0), history=legacy_history, band_layout=layout)
        history = root_track = history - native_lookahead_shader.ROOT_TRACK_BYTES
        code += (f'if(nativeGeometry=={m["id"]}){{bundleVertices={m["vertices"]};bundleBones={count};'
                 f'bundleDepth={manifest["native_hierarchy_depth"]};bundleAppearance={appearance};bundleGlow={glow};'
                 f'bundleHistoryEnd={history};bundleRootTrack={root_track};bundleDenseStride={dense_stride};bundleScale={float(manifest["scale"]):.12f};'
                 f'bundleTextureSize=vec2({float(m["size"][0])},{float(m["size"][1])});return true;}}\n')
    return declarations + code + 'return false;}\n'


def vertex_model(source, model):
    manifest = model['manifest']; count = len(manifest['bones'])
    start = source.index('const int mapParents')
    end = source.index('float mapValue(', start)
    geometry = source[start:end]
    source = source[:start] + '// BUNDLE_GEOMETRY\n' + source[end:]
    start, end = function_span(source, 'float nativeExpression(')
    geometry += source[start:end] + '\n'
    source = source[:start] + '// BUNDLE_EXPRESSIONS\n' + source[end:]
    # Static lookups select a model; the single decoder still takes local bones.
    for name in ('mapParents', 'mapPivots', 'mapOffsets', 'mapCubes', 'mapCorners'):
        source = re.sub(r'\b' + name + r'\[([^\]]+)\]', lambda m: name + 'At(' + m[1] + ')', source)
    source = replace(source, f'if(vertex>={model["vertices"]})', 'if(vertex>=bundleVertices)')
    source = replace(source, f'int stride={count*27};', 'int stride=bundleBones*27;')
    source = replace(source, f'depth<{manifest["native_hierarchy_depth"]};', 'depth<bundleDepth;')
    scale = f'{manifest["scale"]:.12f}'
    source = replace(source, f'p*=vec3(-{scale},{scale},-{scale});', 'p*=vec3(-bundleScale,bundleScale,-bundleScale);')
    width, height = model['size']
    source = replace(source, f'uv=floatUv.xy/vec2({float(width)},{float(height)});', 'uv=floatUv.xy/bundleTextureSize;')
    # Small rigs use inline appearance but the third mode still uses 16128.
    shader_appearance = model['shader_appearance']
    source = replace(source, f'int base=digit(30)==3?{shader_appearance}:', 'int base=digit(30)==3?bundleAppearance:')
    source = replace(source, f'(mapStride==1152?{model["history"]//1152}:{model["history"]//2048})', '(bundleHistoryEnd/mapStride)')
    if manifest.get('native_bone_glow'):
        source = replace(source, f'int glowAt={model["glow"]}+bone*4;', 'int glowAt=bundleGlow+bone*4;')
    source = replace(source, 'mapRuntime=1;mapVertexIndex=', 'mapRuntime=1;if(!selectNativeGeometry())return false;mapVertexIndex=')
    source = replace(source, 'uv=UV0;mapRuntime=0;mapHit=0;', 'uv=UV0;mapRuntime=0;mapHit=0;nativeGeometry=0;')
    source = replace(source, 'flat out int mapRuntime;', 'flat out int mapRuntime;\nflat out int nativeGeometry;')
    return source, namespace(geometry, f'g{model["id"]}_')


def merge_vertex(models, filename):
    setup = parameters(models)
    pieces = []; common = None
    for m in models:
        normalized, geometry = vertex_model((m['source'] / 'pack' / SHADERS / filename).read_text(), m)
        if common is not None and common != normalized:
            diff = '\n'.join(list(difflib.unified_diff(common.splitlines(), normalized.splitlines()))[:50])
            raise ValueError(f'Incompatible shader capabilities for {m["manifest"]["model_id"]}:\n{diff}')
        common = normalized; pieces.append(geometry)
    wrappers = ''
    for name, kind in [('mapParents','int'), ('mapPivots','vec3'), ('mapOffsets','vec3'), ('mapCubes','vec4'), ('mapCorners','ivec4')]:
        wrappers += dispatch(models, kind, name+'At', 'int i', name+'[i]', kind+'(0)')
    wrappers += dispatch(models, 'vec3', 'mapVertexUV', 'int vertex', 'mapVertexUV(vertex)', 'vec3(0)')
    wrappers += dispatch(models, 'float', 'nativeExpression', 'int id,float animTime', 'nativeExpression(id,animTime)', '0.0')
    # Identity is shared with the outline main, while each carrier's lookup stays local.
    wrappers += 'int outlineCanonical=-1;\nint outlineVertex(inout vec3 position){\n'
    for m in models:
        i = m['id']
        wrappers += f'if(nativeGeometry=={i}){{int v=g{i}_outlineVertex(position);outlineCanonical=g{i}_outlineCanonical;return v;}}\n'
    wrappers += 'return -1;}\n'
    source = common.replace('// BUNDLE_GEOMETRY', setup + ''.join(pieces) + wrappers).replace('// BUNDLE_EXPRESSIONS\n', '')
    source = share_identical_carrier_tables(source)
    source = native_lookahead_shader.shader(source)
    return compact_outline_directory(source) if filename == 'rendertype_outline.vsh' else source


def share_identical_carrier_tables(source):
    """Share byte-identical carrier identity data without adding lookup indirection.

    Model topology and geometry stay local. If a carrier table differs in type
    or contents, retain all of its original declarations and references.
    """
    for table in ('outlineDirectory', 'outlineCandidate', 'outlineNormals'):
        pattern = re.compile(r'^const (\w+) (g\d+_' + table + r')\[\]=(.*);\n', re.M)
        matches = list(pattern.finditer(source))
        if len(matches) < 2 or len({(m[1], m[3]) for m in matches}) != 1:
            continue
        for match in reversed(matches[1:]):
            source = source[:match.start()] + source[match.end():]
        old_names = '|'.join(re.escape(m[2]) for m in matches)
        source = re.sub(r'\b(?:' + old_names + r')\b', 'shared_' + table, source)
    return source


def texture_size_function(models):
    return 'vec2 bundleTextureSize(){\n' + ''.join(
        f'if(nativeGeometry=={m["id"]})return vec2({float(m["size"][0])},{float(m["size"][1])});\n' for m in models
    ) + 'return vec2(1);}\n'


def merge_fragment(models, filename):
    common = None; pieces = []
    outline = filename.startswith('rendertype_outline')
    for m in models:
        source = (m['source'] / 'pack' / SHADERS / filename).read_text()
        if outline:
            start = source.index('\n', source.index('out vec4 fragColor;')) + 1
            end = source.index('void main(){', start)
        else:
            start = source.index('\n', source.index('#if defined(PER_FACE_LIGHTING)')) + 1
            end = source.index('\n#else\nvec4 wseeStaticColor', start)
        pieces.append(namespace(source[start:end], f'g{m["id"]}_'))
        source = source[:start] + '// BUNDLE_TEXTURES\n' + source[end:]
        width, height = m['size']
        source = replace(source, f'vec2({float(width)},{float(height)})', 'bundleTextureSize()')
        source = source.replace('#version 330', '#version 330\nflat in int nativeGeometry;')
        if common is not None and source != common:
            raise ValueError(f'Incompatible fragment contracts: {filename}')
        common = source
    wrappers = dispatch(models, 'vec4', 'wseeStaticColor', 'ivec2 pixel', 'wseeStaticColor(pixel)', 'vec4(0)')
    if outline:
        wrappers += dispatch(models, 'vec2', 'outlineTextureUV', 'int cube,vec3 corner', 'outlineTextureUV(cube,corner)', 'vec2(0)')
    else:
        # The vanilla variants outside the map carrier guard still compile the
        # conditional texture expression, so the size helper is unconditional.
        common = common.replace('flat in int nativeGeometry;', 'flat in int nativeGeometry;\n' + texture_size_function(models))
    return common.replace('// BUNDLE_TEXTURES', ''.join(pieces) + wrappers + (texture_size_function(models) if outline else ''))


def build(sources, out, channels, asset_roots=None, cpu_models=(), cpu_asset_root=None, shader_target='both'):
    if not 1 <= len(sources) <= 16382 or not 1 <= channels <= 1024:
        raise ValueError('Expected 1..16382 model types and 1..1024 channels per type')
    if out.exists():
        raise ValueError('Use a fresh output directory; do not merge stale shader/model assets')
    if shader_target not in ('default', 'apple', 'both'):
        raise ValueError('shader_target must be default, apple or both')
    out = out.absolute()
    out.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='.worldseed-bundle-', dir=out.parent) as temporary:
        staged = Path(temporary) / 'bundle'
        report = _build(sources, staged, channels, asset_roots, cpu_models, cpu_asset_root, shader_target)
        staged.rename(out)
        return report


def load_models(sources, asset_roots):
    models = []
    identities = set()
    asset_roots = asset_roots or [source.parent / 'assets' for source in sources]
    if len(asset_roots) == 1:
        asset_roots = asset_roots * len(sources)
    if len(asset_roots) != len(sources):
        raise ValueError('One asset root is required per source')
    for slot, source in enumerate(sources, 1):
        manifest = json.loads((source / 'runtime_manifest.json').read_text())
        palette = manifest['palette_ids']
        legacy_id = (
            palette.index(50) + (palette.index(122) << 7)
            if 50 in palette and 122 in palette
            else 16384
        )
        i = slot + (slot >= legacy_id)
        if not all(
            manifest.get(key)
            for key in (
                'native_outline',
                'native_progress',
                'indexed_native_pose',
                'packed_native_samples',
                'piecewise_native_pose',
            )
        ):
            raise ValueError(
                'Bundle inputs require the complete indexed outline/piecewise decoder'
            )
        if manifest.get('native_geometry_id', 0):
            raise ValueError('Bundle inputs must be single-model packs')
        if manifest['model_id'] in identities:
            raise ValueError('Duplicate model type')
        identities.add(manifest['model_id'])
        if models and any(
            manifest.get(k, False) != models[0]['manifest'].get(k, False)
            for k in CAPABILITIES
        ):
            raise ValueError(
                'Bundle inputs must negotiate identical decoder capabilities'
            )
        contract = json.loads((source / 'model_contract.json').read_text())
        with Image.open(source / 'runtime_texture.png') as im:
            size = im.size
        models.append(
            dict(
                id=i,
                source=source,
                assets=asset_roots[slot - 1],
                manifest=manifest,
                size=size,
                vertices=len(contract['descriptors']),
                # Face-packed carriers order visible faces, whole-cube ones order cubes.
                lod=(manifest['native_face_carrier']['detail_levels'] if manifest.get('native_face_carrier')
                     else detail_levels(contract['descriptors'])),
            )
        )
    return models


CPU_ITEM_PATH = Path('assets/minecraft/items/magma_cream.json')


def load_cpu_models(models, cpu_models, cpu_asset_root):
    """CPU-only models (RenderMode.CPU props) shipped in the bundle without GPU shaders."""
    root = cpu_asset_root or models[0]['assets']
    selected = []
    taken = {m['manifest']['model_id'] for m in models}
    for model_id in cpu_models:
        if model_id in taken:
            raise ValueError('Duplicate model type: ' + model_id)
        taken.add(model_id)
        selected.append(dict(model_id=model_id, assets=root, pack=root / 'resourcepack'))
    return selected


def merge_cpu_mappings(models, cpu_models=()):
    # Independently compiled CPU packs reuse custom-model-data IDs. Rebind the
    # selected models as well, otherwise a later CPU fallback shows another rig.
    mappings = {}
    cpu_entries = []
    cpu_id = 1
    sources = [(m, m['manifest']['model_id'], m['assets'], m['source'] / 'pack') for m in models]
    sources += [(c, c['model_id'], c['assets'], c['pack']) for c in cpu_models]
    for owner, model_id, assets, pack in sources:
        folders = set()
        data = json.loads((assets / 'model_mappings.json').read_text())
        item = json.loads((pack / CPU_ITEM_PATH).read_text())['model']
        if item.get('type') not in (
            'range_dispatch',
            'minecraft:range_dispatch',
        ) or item.get('property') not in (
            'custom_model_data',
            'minecraft:custom_model_data',
        ):
            raise ValueError('Unsupported CPU item dispatch contract')
        original = {entry['threshold']: entry['model'] for entry in item['entries']}
        selected = {
            key: value
            for key, value in data.items()
            if key.startswith(model_id + '/')
        }
        if not selected:
            raise ValueError('Missing CPU model mappings: ' + model_id)
        for name, value in sorted(selected.items()):
            value = dict(value)
            ids = {}
            for state, old in sorted(value['id'].items()):
                if old not in original:
                    raise ValueError('Missing CPU item definition')
                ids[state] = cpu_id
                cpu_entries.append(dict(threshold=cpu_id, model=original[old]))
                cpu_id += 1
                folders.add(model_folder(original[old]))
            value['id'] = ids
            mappings[name] = value
        # Where the pack keeps this model's files. PackBuilder renames what is not a legal
        # resource path, so this is not always the model id.
        owner['folders'] = sorted(folders - {None}) or [model_id]
    return mappings, cpu_entries


def model_folder(item_model):
    """``worldseed:mobs/<folder>/<state>/<bone>`` -> ``<folder>``; None for anything else."""
    reference = item_model.get('model') if isinstance(item_model, dict) else None
    if not isinstance(reference, str) or not reference.startswith('worldseed:mobs/'):
        return None
    parts = reference.removeprefix('worldseed:mobs/').split('/')
    return '/'.join(parts[:-2]) if len(parts) > 2 else None


def copy_model_resources(model, pack):
    source = model["source"]
    for path in (source / 'pack').rglob('*'):
        if not path.is_file():
            continue
        relative = path.relative_to(source / 'pack')
        # Input fixture roots can contain unrelated versions of another
        # selected model. Import this entry's own geometry/textures only.
        if any(
            relative.as_posix().startswith(prefix)
            and not any(relative.as_posix().startswith(prefix + folder + '/') for folder in model['folders'])
            for prefix in (
                'assets/worldseed/models/mobs/',
                'assets/worldseed/textures/item/',
            )
        ):
            continue
        if (
            relative == CPU_ITEM_PATH
            or relative.parent == SHADERS
            or (
                relative.parent == Path('assets/worldseed/items')
                and relative.stem.startswith('map_pose')
            )
        ):
            continue
        target = pack / relative
        if target.exists() and target.read_bytes() != path.read_bytes():
            raise ValueError('Conflicting resource: ' + str(relative))
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(path, target)


def _compact_special_copy(entry, map_id, shift_y):
    out = copy.deepcopy(entry)
    t = out.get('transformation')
    if t is not None:
        if shift_y != 0.0 and 'translation' in t:
            tr = list(t['translation'])
            tr[1] = tr[1] + shift_y
            t['translation'] = tr
        if 'right_rotation' in t:
            t['right_rotation'] = [round(x, 7) for x in t['right_rotation']]
    model_def = out.get('model')
    if isinstance(model_def, dict) and 'texture' in model_def:
        model_def['texture'] = f'minecraft:map/{map_id}'
    return out


def _build_compact_slot_model(base_copies, glow_copies, lod_counts, map_id, shift_y):
    """Build a single slot's item model without duplicating LOD prefix copies."""
    full = [_compact_special_copy(c, map_id, shift_y) for c in base_copies]
    if not lod_counts:
        normal = {'type': 'minecraft:composite', 'models': full}
    else:
        lods = [(level, count) for level, count in enumerate(lod_counts, 1)]
        cuts = sorted({count for _, count in lods} | {len(full)})
        chunks = []
        prev = 0
        for cut in cuts:
            part = full[prev:cut]
            if not part:
                continue
            if prev == 0:
                chunks.extend(part)
            else:
                hide_at = min(lvl for lvl, cnt in lods if cnt <= prev)
                sub = part[0] if len(part) == 1 else {'type': 'minecraft:composite', 'models': part}
                chunks.append({
                    'type': 'minecraft:range_dispatch',
                    'property': 'minecraft:custom_model_data',
                    'index': 1,
                    'entries': [{'threshold': float(hide_at), 'model': {'type': 'minecraft:empty'}}],
                    'fallback': sub,
                })
            prev = cut
        normal = {'type': 'minecraft:composite', 'models': chunks}
    if glow_copies is not None:
        glow = {
            'type': 'minecraft:composite',
            'models': [_compact_special_copy(c, map_id, shift_y) for c in glow_copies],
        }
        return {
            'type': 'minecraft:range_dispatch',
            'property': 'minecraft:custom_model_data',
            'index': 1,
            'entries': [{'threshold': 8.0, 'model': glow}],
            'fallback': normal,
        }
    return normal


def _write_compact_item_dispatch(pack, gid, slot_specs, base_copies, glow_copies, lod_counts):
    """Write all slots, LODs, and optional glow carrier for one model into a single range_dispatch JSON."""
    entries = [
        {
            'threshold': float(slot_idx),
            'model': _build_compact_slot_model(base_copies, glow_copies, lod_counts, map_id, shift_y),
        }
        for slot_idx, map_id, shift_y in slot_specs
    ]
    doc = {
        'model': {
            'type': 'minecraft:range_dispatch',
            'property': 'minecraft:custom_model_data',
            'index': 0,
            'entries': entries,
        }
    }
    target = pack / f'assets/worldseed/items/map_pose_g{gid}.json'
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(json.dumps(doc, separators=(',', ':')))


def _model_quarters(model):
    """Return (quarters, dense_slot_bytes) where each quarter is 4096 bytes of a 128x128 map.

    With 5-tick playback lag (retireThrough(next - 7)), continuous per-tick observed motion
    (head tracking or budget-denied bursts) keeps 7 history slots live plus up to 2 slots for
    the current tick's past+ahead commit, so every band needs at least 9 dense slots.
    """
    count = len(model['manifest']['bones'])
    min_slots = 9
    # Small/medium rigs (<= 24 bones) whose poses are small fit in 512-byte compact slots (13 slots in 8192 B -> 2 quarters).
    if count <= 24 and checked_pose_bytes(model['assets'], model['manifest']['model_id']) <= 512:
        layout = NativeMapLayout.for_bones(count, band_bytes=8192)
        tail = layout.glow_offset if model['manifest'].get('native_bone_glow') else layout.appearance_offset
        if tail - native_lookahead_shader.ROOT_TRACK_BYTES >= min_slots * 512:
            return 2, 512
    # Larger rigs (> 24 bones) need full 16384 B maps (13 x 1152 B slots, 7 x 2048 B legacy slots).
    return 4, 1152


def _plan_shared_slots(models, channels):
    """Assign fixed (map_id, quarter) slots per model: two half-map models per map, or one full-map model."""
    next_map = 784322
    all_map_ids = []
    slots_by_model = {m['id']: [] for m in models}
    for m in sorted(models, key=lambda m: m['quarters']):
        quarters = (0, 2) if m['quarters'] == 2 else (0,)
        for _ in range(-(-channels // len(quarters))):
            all_map_ids.append(next_map)
            slots_by_model[m['id']] += [(next_map, q) for q in quarters]
            next_map += 1

    return all_map_ids, slots_by_model


def write_runtime_model(model, out, channels, shared_slots=None):
    i = model["id"]
    source = model["source"]
    pack = out / "pack"
    dest = out / 'models' / str(i)
    dest.mkdir(parents=True)
    quarters = model.get('quarters', 4)
    band_bytes = model.get('band_bytes', 16384)
    dense_slot_bytes = model.get('dense_slot_bytes', 1152)
    manifest = dict(model['manifest'], native_geometry_id=i, native_root_track=True)
    if band_bytes < 16384:
        layout = model['band_layout']
        manifest['native_band_bytes'] = band_bytes
        if dense_slot_bytes != 1152:
            manifest['native_dense_slot_bytes'] = dense_slot_bytes
        if manifest.get('native_bone_glow'):
            manifest['native_bone_glow_offset'] = layout.glow_offset
    (dest / 'runtime_manifest.json').write_text(json.dumps(manifest, indent=2))
    for name in ('model_contract.json', 'pose_windows.json', 'runtime_texture.png'):
        shutil.copy2(source / name, dest / name)
    (dest / 'pack').symlink_to('../../pack', target_is_directory=True)
    (dest / 'outline').mkdir()
    (dest / 'outline/pack').symlink_to('../../../pack', target_is_directory=True)
    (dest / 'outline/runtime_manifest.json').symlink_to('../runtime_manifest.json')
    bindings = []
    base_copies = json.loads((source / 'pack/assets/worldseed/items/map_pose.json').read_text())['model']['models']
    glow_path = source / 'pack/assets/worldseed/items/map_pose_glow.json'
    glow_copies = (
        json.loads(glow_path.read_text())['model']['models']
        if model['manifest'].get('native_face_carrier')
        else None
    )
    item_model_id = f'worldseed:map_pose_g{i}'

    if shared_slots is not None:
        slot_specs = []
        for slot_idx, (map_id, quarter) in enumerate(shared_slots):
            band_offset = quarter * 4096
            shift_y = float(quarter * 2048)
            slot_specs.append((slot_idx, map_id, shift_y))
            bindings.append(dict(
                map_id=map_id,
                item_model=item_model_id,
                item_slot=slot_idx,
                band_offset=band_offset,
                band_bytes=band_bytes,
            ))
        _write_compact_item_dispatch(pack, i, slot_specs, base_copies, glow_copies, model['lod'])
        return dict(
            runtime_only=True,
            runtime_manifest=f'models/{i}/runtime_manifest.json',
            shared_maps=True,
            shared_band_bytes=band_bytes,
            channels=bindings,
            detail_levels=len(model['lod']),
            glow_carrier=glow_copies is not None,
        )

    bands = 4 // quarters if 4 % quarters == 0 else 1
    slot_specs = []
    for channel in range(channels):
        map_slot, band = divmod(channel, bands)
        quarter = band * (4 // bands)
        band_offset = quarter * 4096
        shift_y = float(quarter * 2048)
        map_id = 784322 + (i - 1) * channels + map_slot
        slot_specs.append((channel, map_id, shift_y))
        entry = dict(map_id=map_id, item_model=item_model_id, item_slot=channel)
        if bands > 1:
            entry['band_offset'] = band_offset
            entry['band_bytes'] = band_bytes
        bindings.append(entry)
    _write_compact_item_dispatch(pack, i, slot_specs, base_copies, glow_copies, model['lod'])
    return dict(
        runtime_only=True,
        runtime_manifest=f'models/{i}/runtime_manifest.json',
        channels=bindings,
        detail_levels=len(model['lod']),
        glow_carrier=glow_copies is not None,
    )


# A lower level of detail keeps the largest cubes: those covering this share of the surface.
LOD_COVERAGE = (0.97, 0.90, 0.70)
CARRIER_VERTICES = 216


def detail_levels(descriptors):
    """Carrier copies per level of detail, most detailed first; only levels that save a copy."""
    cubes = [descriptors[i:i + 24] for i in range(0, len(descriptors), 24)]
    areas = []
    for cube in cubes:
        points = [d['localVertex'] for d in cube]
        size = [max(p[i] for p in points) - min(p[i] for p in points) for i in range(3)]
        areas.append(2.0 * (size[0] * size[1] + size[1] * size[2] + size[0] * size[2]))
    total = float(sum(areas)) or 1.0
    full = -(-len(descriptors) // CARRIER_VERTICES)
    levels = []
    for coverage in LOD_COVERAGE:
        covered = 0.0; copies = full
        for count in range(1, full + 1):
            covered = sum(areas[:count * CARRIER_VERTICES // 24]) / total
            if covered >= coverage:
                copies = count; break
        if copies < (levels[-1] if levels else full):
            levels.append(copies)
    return levels


def copy_cpu_model_resources(cpu_model, pack):
    for prefix in ('assets/worldseed/models/mobs', 'assets/worldseed/textures/item'):
        for folder in cpu_model['folders']:
            source = cpu_model['pack'] / prefix / folder
            if source.is_dir():
                shutil.copytree(source, pack / prefix / folder, dirs_exist_ok=True)


def write_cpu_assets(models, out, mappings, cpu_entries, cpu_models=()):
    pack = out / "pack"
    assets = out / 'assets'
    assets.mkdir(parents=True)
    (assets / 'model_mappings.json').write_text(
        json.dumps(mappings, separators=(',', ':'))
    )
    (assets / 'resourcepack').symlink_to('../pack', target_is_directory=True)
    for m in models:
        model = m['manifest']['model_id']
        target = assets / 'models' / model
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copytree(m['assets'] / 'models' / model, target)
    for c in cpu_models:
        target = assets / 'models' / c['model_id']
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copytree(c['assets'] / 'models' / c['model_id'], target)
    for source in {m['assets'] for m in models}:
        map_resident_bundle.copy_particles(Path(source), assets)
    target = pack / CPU_ITEM_PATH
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(
        json.dumps(
            dict(
                model=dict(
                    type='range_dispatch',
                    property='custom_model_data',
                    entries=cpu_entries,
                )
            ),
            separators=(',', ':'),
        )
    )


def _build(sources, out, channels, asset_roots, cpu_models=(), cpu_asset_root=None, shader_target='both'):
    models = load_models(sources, asset_roots)
    for m in models:
        quarters, dense_slot_bytes = _model_quarters(m)
        m['quarters'] = quarters
        m['band_bytes'] = quarters * 4096
        m['dense_slot_bytes'] = dense_slot_bytes
    shared_pool = len(models) > 1 and any(m['quarters'] < 4 for m in models)
    shared_map_ids = None
    shared_slots = None
    if shared_pool:
        shared_map_ids, shared_slots = _plan_shared_slots(models, channels)
    cpu_models = load_cpu_models(models, cpu_models, cpu_asset_root)
    # Compile and compare every shader before creating any output.
    generated = {
        name: merge_vertex(models, name)
        for name in ('entity.vsh', 'rendertype_outline.vsh')
    }
    generated.update(
        {
            name: merge_fragment(models, name)
            for name in ('entity.fsh', 'rendertype_outline.fsh')
        }
    )
    generated = optimize_bundle_shaders.optimize_bundle(generated, models)
    # Keep EmotePlayer skins working: the GPU pack replaces the shader they rely on.
    if any(player_emote_shader.uses_player_emotes(m['assets'] / 'resourcepack') for m in models):
        generated['entity.vsh'] = player_emote_shader.merge_vertex(generated['entity.vsh'])
        generated['entity.fsh'] = player_emote_shader.merge_fragment(generated['entity.fsh'])
    mappings, cpu_entries = merge_cpu_mappings(models, cpu_models)
    pack = out / 'pack'
    entries = []
    for model in models:
        copy_model_resources(model, pack)
        entries.append(write_runtime_model(
            model, out, channels,
            shared_slots=shared_slots[model['id']] if shared_slots is not None else None,
        ))
    for cpu_model in cpu_models:
        copy_cpu_model_resources(cpu_model, pack)
    write_cpu_assets(models, out, mappings, cpu_entries, cpu_models)
    finalized = {}
    for filename, source in generated.items():
        family, stage = filename.rsplit('.', 1)
        finalized[filename] = finalize(source, family, stage)

    def write_shaders_and_zip(zip_path, transform):
        for filename, source in finalized.items():
            target = pack / SHADERS / filename
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(transform(source, filename.rsplit('.', 1)[1]))
        with zipfile.ZipFile(
            zip_path, 'w', zipfile.ZIP_DEFLATED, compresslevel=9
        ) as archive:
            for path in sorted(pack.rglob('*')):
                if path.is_file():
                    archive.write(path, path.relative_to(pack))

    (pack / SHADERS).mkdir(parents=True, exist_ok=True)
    shutil.copy2(
        models[0]['source'] / 'pack' / SHADERS / 'text.vsh', pack / SHADERS / 'text.vsh'
    )
    index_doc = dict(version=1, models=entries)
    if shared_map_ids is not None:
        index_doc['shared_map_ids'] = shared_map_ids
    (out / 'render-pack.json').write_text(
        json.dumps(index_doc, indent=2)
    )

    apple_zip_bytes = None
    if shader_target == 'apple':
        write_shaders_and_zip(out / 'resource-pack.zip', lambda source, stage: const_tables(source))
    else:
        if shader_target == 'both':
            apple_zip = out / 'resource-pack-apple.zip'
            write_shaders_and_zip(apple_zip, lambda source, stage: const_tables(source))
            apple_zip_bytes = apple_zip.stat().st_size
        # Write default pack last so pack/ on disk matches resource-pack.zip (NVIDIA + Mesa).
        # Small tables: NVIDIA reserves VRAM for large fragment tables and compiles large ones slowly.
        write_shaders_and_zip(
            out / 'resource-pack.zip',
            lambda source, stage: chunk_tables(merge_models(private_tables(source), stage), stage)
        )
    # The legacy pack: the same pack without the shaders or GPU carrier items, for players who
    # render on the CPU (OpenGL backend, slow computers). Same item IDs, so one model_mappings.json serves both.
    with zipfile.ZipFile(out / 'resource-pack-legacy.zip', 'w', zipfile.ZIP_DEFLATED, compresslevel=6) as legacy:
        for path in sorted(pack.rglob('*')):
            if not path.is_file():
                continue
            rel = path.relative_to(pack)
            if SHADERS in rel.parents:
                continue
            if rel.parts[:2] == ('assets', 'worldseed') and rel.name.startswith('map_pose'):
                continue
            legacy.write(path, rel)

    total_carrier_pieces = sum(math.ceil(m['vertices'] / 216) for m in models) * channels
    if total_carrier_pieces > 34000:
        print(
            f'WARNING: Pack emits {total_carrier_pieces:,} carrier pieces '
            f'({len(models)} models x {channels} channels), exceeding the ~34,000 '
            f'safe budget for a 2 GB Minecraft client heap. Clients with 2 GB RAM may run out of memory '
            f'loading the pack; lower --channels or reduce GPU model count.',
            file=sys.stderr,
        )

    report = dict(
        models=[
            dict(id=m['id'], model=m['manifest']['model_id'], vertices=m['vertices'])
            for m in models
        ],
        cpu_models=[c['model_id'] for c in cpu_models],
        channels_per_type=channels,
        total_carrier_pieces=total_carrier_pieces,
        shader_target=shader_target,
        shader_bytes={name: len(source.encode()) for name, source in generated.items()},
        zip_bytes=(out / 'resource-pack.zip').stat().st_size,
    )
    if apple_zip_bytes is not None:
        report['apple_zip_bytes'] = apple_zip_bytes
    (out / 'bundle-report.json').write_text(json.dumps(report, indent=2))
    return report


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source', type=Path, action='append', required=True)
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('--channels', type=int, default=64, help='Reserved simultaneous native models per type (1..1024, default 64)')
    parser.add_argument(
        '--asset-root',
        type=Path,
        action='append',
        help='Compiled CPU assets: one for all sources, or one per source; default SOURCE/../assets',
    )
    parser.add_argument(
        '--cpu-model',
        action='append',
        default=[],
        help='Model ID to ship as CPU-only (RenderMode.CPU): no GPU shaders or map channels',
    )
    parser.add_argument(
        '--cpu-asset-root',
        type=Path,
        help='Compiled assets containing the --cpu-model entries; default: first asset root',
    )
    parser.add_argument(
        '--shader-target',
        choices=('default', 'apple', 'both'),
        default='both',
        help='Shader table layout: default (NVIDIA/AMD/Intel), apple (macOS/MoltenVK const tables), or both (default)',
    )
    args = parser.parse_args()
    print(
        json.dumps(
            build(
                [p.resolve() for p in args.source],
                args.out.resolve(),
                args.channels,
                [p.resolve() for p in args.asset_root] if args.asset_root else None,
                args.cpu_model,
                args.cpu_asset_root.resolve() if args.cpu_asset_root else None,
                args.shader_target,
            ),
            indent=2,
        )
    )
