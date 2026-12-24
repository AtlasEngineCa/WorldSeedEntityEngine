#!/usr/bin/env python3
"""Check resource-pack core shaders against Minecraft 26.4's shader pipeline, without a client.

26.4 compiles every core shader with shaderc (GLSL -> SPIR-V, Vulkan 1.2 target, automatic
uniform bindings, no automatic locations) for each render pipeline that uses it, then rejects a
pipeline whose reflected interface does not match (PipelineBuilder / PipelineValidator). A
single failure fails the whole resource reload, and the client then disables every selected
pack. This tool reproduces those steps with glslangValidator and spirv-dis/spirv-val:

* every entity/item/text/rendertype_outline pipeline variant the client precompiles, including
  the improved-transparency (OIT) stages, with that variant's shader defines;
* includes resolved like the client: the pack's shaders/include first, then vanilla;
* every declared uniform block/sampler must be in the pipeline's bind groups, with a matching
  kind (vanilla's guards exist because unused declarations still count);
* vertex inputs must exist in the pipeline's vertex format with a compatible type;
* each fragment input needs a vertex output at the same location with the same base type,
  vector size and flat qualifier; component decorations are rejected.

Overridden stages are paired with vanilla's other stage (tools/vanilla-26.4). With no pack
arguments it checks vanilla itself, which must pass.

    python3 tools/check_shaders_26_4.py build/performance/real-native-26.4/wither/runtime-pack.zip
"""
import argparse
import concurrent.futures
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / 'tools'))
from vanilla_shaders import SHADERS as VANILLA_SHADERS  # noqa: E402

UNIFORM_BUFFERS = {'Globals', 'Projection', 'DynamicTransforms', 'Fog', 'Lighting'}
INPUT_ATTACHMENTS = {'DepthBoundsSampler', 'AccumulateSampler', 'Bins0', 'Bins1'}
FORMATS = {  # DefaultVertexFormat element name -> (SPIR-V base type, component count)
    'ENTITY': dict(Position=('float', 3), Color=('float', 4), UV0=('float', 2), UV1=('int', 2),
                   UV2=('int', 2), Normal=('float', 4)),
    'POSITION_TEX_COLOR': dict(Position=('float', 3), UV0=('float', 2), Color=('float', 4)),
    'POSITION_TEX_LIGHTMAP_COLOR': dict(Position=('float', 3), UV0=('float', 2), Color=('float', 4),
                                        UV2=('int', 2)),
}
FORMATS['ENTITY_GLINT_SPECIAL'] = {**FORMATS['ENTITY'], 'UV3': ('float', 2)}
OIT_BASE = ['OIT', 'OIT_NUMBER_OF_DEPTH_BINS=8', 'OIT_TRANSMITTANCE_TARGET_COUNT=2']
OIT_STAGES = {  # RenderPipelines.OIT_*_SNIPPET
    'depth_bounds': (['OIT_ALPHA_ONLY', 'OIT_DEPTH_BOUNDS'], {'Globals', 'Projection'}),
    'transmittance': (['OIT_ALPHA_ONLY', 'OIT_TRANSMITTANCE'], {'Globals', 'Projection', 'DepthBoundsSampler'}),
    'accumulate': (['OIT_ACCUMULATE'], {'Projection', 'DepthBoundsSampler', 'Bins0', 'Bins1'}),
}
# EntityRenderPipelineVariant: name, lighting, flags (glint/cutout/... as in the record).
ENTITY_VARIANTS = [
    ('solid', 'DEFAULT', 'overlay'),
    ('solid_glint', 'DEFAULT', 'overlay glint'),
    ('cutout', 'PER_FACE', 'overlay cutout'),
    ('cutout_cull', 'DEFAULT', 'overlay cutout'),
    ('cutout_dissolve', 'PER_FACE', 'overlay cutout dissolve'),
    ('armor_cutout_no_cull', 'PER_FACE', 'cutout'),
    ('armor_cutout_no_cull_glint', 'PER_FACE', 'cutout glint'),
    ('armor_decal_cutout_no_cull', 'PER_FACE', 'cutout'),
    ('wolf_armor_cracks', 'PER_FACE', 'cutout'),
    ('end_crystal_beam', 'DEFAULT', 'cutout'),
    ('banner_pattern', 'DEFAULT', ''),
    ('translucent', 'PER_FACE', 'oit overlay cutout'),
    ('translucent_cull', 'DEFAULT', 'oit overlay cutout'),
    ('translucent_emissive', 'PER_FACE', 'oit overlay cutout emissive'),
    ('breeze_wind', 'NONE', 'oit cutout texmat'),
    ('eyes', 'NONE', 'oit cutout emissive'),
    ('energy_swirl', 'NONE', 'oit cutout emissive texmat additive'),
]
ITEM_VARIANTS = [('cutout', False, None), ('cutout_glint', False, 'normal'), ('cutout_glint_special', False, 'special'),
                 ('translucent', True, None), ('translucent_glint', True, 'normal'),
                 ('translucent_glint_special', True, 'special')]
# TextRenderPipelineVariant: name, supportsOit, grayscale, affectedByFogAndLight.
TEXT_VARIANTS = [('world', True, False, True), ('world_grayscale', True, True, True), ('gui', False, False, False),
                 ('gui_grayscale', False, True, False), ('world_polygon_offset', True, False, True),
                 ('world_grayscale_polygon_offset', True, True, True), ('world_see_through', False, False, False),
                 ('world_grayscale_see_through', False, True, False)]


def stages(name, supports_oit, defines, groups, oit_setup=(), color_output=None):
    """RenderPipelines.finishDynamicPipeline: non-OIT pipeline plus three OIT stage pipelines."""
    color_defines, color_groups = color_output or ([], set())
    yield name, defines + color_defines, groups | color_groups
    if supports_oit:
        for stage, (stage_defines, stage_groups) in OIT_STAGES.items():
            extra_defines, extra_groups = (color_defines, color_groups) if stage == 'accumulate' else ([], set())
            yield (f'oit_{stage}_{name}', defines + list(oit_setup) + OIT_BASE + stage_defines + extra_defines,
                   groups | {'Globals'} | stage_groups | extra_groups)


def pipelines():
    """(family, pipeline name, defines, bind-group uniform names, vertex format)."""
    for name, lighting, flags in ENTITY_VARIANTS:
        flags = set(flags.split())
        defines = []
        groups = {'Globals', 'Projection', 'DynamicTransforms', 'Fog', 'Sampler0'}
        if lighting == 'NONE':
            defines.append('NO_CARDINAL_LIGHTING')
        else:
            groups.add('Lighting')
            if lighting == 'PER_FACE':
                defines.append('PER_FACE_LIGHTING')
        if 'cutout' in flags:
            defines.append('ALPHA_CUTOUT=0.1')
        if 'glint' in flags:
            defines.append('GLINT');groups.add('GlintSampler')
        if 'texmat' in flags:
            defines.append('APPLY_TEXTURE_MATRIX')
        if 'dissolve' in flags:
            defines.append('DISSOLVE');groups.add('DissolveMaskSampler')
        color = ([] if 'overlay' in flags else ['NO_OVERLAY']) + (['EMISSIVE'] if 'emissive' in flags else [])
        color_groups = ({'Sampler1'} if 'overlay' in flags else set()) | (set() if 'emissive' in flags else {'Sampler2'})
        for pipeline, pipeline_defines, pipeline_groups in stages(
                'entity_' + name, 'oit' in flags, defines, groups,
                ['OIT_ADDITIVE'] if 'additive' in flags else [], (color, color_groups)):
            yield 'entity', pipeline, pipeline_defines, pipeline_groups, 'ENTITY'
    for name, supports_oit, glint in ITEM_VARIANTS:
        defines = ['ALPHA_CUTOUT=0.1']
        groups = {'Globals', 'Projection', 'DynamicTransforms', 'Fog', 'Lighting', 'Sampler0'}
        vertex_format = 'ENTITY'
        if glint:
            defines.append('GLINT');groups.add('GlintSampler')
        if glint == 'special':
            defines.append('GLINT_SPECIAL');vertex_format = 'ENTITY_GLINT_SPECIAL'
        for pipeline, pipeline_defines, pipeline_groups in stages(
                'item_' + name, supports_oit, defines, groups, (), ([], {'Sampler1', 'Sampler2'})):
            yield 'item', pipeline, pipeline_defines, pipeline_groups, vertex_format
    yield ('rendertype_outline', 'outline', [], {'Globals', 'Projection', 'DynamicTransforms', 'Sampler0'},
           'POSITION_TEX_COLOR')
    for name, supports_oit, grayscale, fog_and_light in TEXT_VARIANTS:
        defines = (['AFFECTED_BY_FOG_AND_LIGHT'] if fog_and_light else []) + (['IS_GRAYSCALE'] if grayscale else [])
        groups = {'Globals', 'Projection', 'DynamicTransforms', 'Sampler0'} | ({'Fog', 'Sampler2'} if fog_and_light else set())
        vertex_format = 'POSITION_TEX_LIGHTMAP_COLOR' if fog_and_light else 'POSITION_TEX_COLOR'
        for pipeline, pipeline_defines, pipeline_groups in stages('text_' + name, supports_oit, defines, groups):
            yield 'text', pipeline, pipeline_defines, pipeline_groups, vertex_format


class Pack:
    """Resource-pack shader files, overlaid on vanilla 26.4 like the client's resource manager."""

    def __init__(self, path):
        self.path = path
        self.files = {}
        if path is None:
            return
        path = Path(path)
        if path.is_dir():
            for file in path.rglob('*'):
                relative = file.relative_to(path).as_posix()
                if file.is_file() and '/shaders/' in relative:
                    self.files[relative] = file.read_text()
        else:
            with zipfile.ZipFile(path) as archive:
                for name in archive.namelist():
                    if '/shaders/' in name and not name.endswith('/'):
                        self.files[name] = archive.read(name).decode()

    def overrides(self, family):
        return any(f'assets/minecraft/shaders/core/{family}.{stage}' in self.files for stage in ('vsh', 'fsh'))

    def overrides_includes(self):
        return any('/shaders/include/' in name for name in self.files)

    def core(self, family, stage):
        name = f'assets/minecraft/shaders/core/{family}.{stage}'
        if name in self.files:
            return self.files[name], 'pack'
        return (VANILLA_SHADERS / 'core' / f'{family}.{stage}').read_text(), 'vanilla'

    def include(self, identifier):
        namespace, _, path = identifier.partition(':')
        if not path:
            namespace, path = 'minecraft', identifier
        name = f'assets/{namespace}/shaders/include/{path}'
        if name in self.files:
            return self.files[name]
        vanilla = VANILLA_SHADERS / 'include' / path
        if namespace == 'minecraft' and vanilla.is_file():
            return vanilla.read_text()
        raise ValueError(f'include <{identifier}> not found')

    def expand(self, source, depth=0):
        """shaderc include callback emulation: textual inclusion; vanilla includes are guarded."""
        if depth > 32:
            raise ValueError('include recursion')
        return re.sub(r'^[ \t]*#include[ \t]+<([^>]+)>', lambda m: self.expand(self.include(m.group(1)), depth + 1),
                      source, flags=re.M)


def reflect(disassembly):
    names, decorations, member_builtin, types, constants, variables = {}, {}, set(), {}, {}, []
    for line in disassembly.splitlines():
        words = line.split()
        if not words:
            continue
        if words[0] == 'OpName':
            names[words[1]] = line.split('"')[1]
        elif words[0] == 'OpDecorate':
            decorations.setdefault(words[1], []).append(words[2:])
        elif words[0] == 'OpMemberDecorate' and words[3] == 'BuiltIn':
            member_builtin.add(words[1])
        elif len(words) > 2 and words[1] == '=':
            result, op, args = words[0], words[2], words[3:]
            if op == 'OpVariable':
                variables.append((result, args[0], args[1]))
            elif op == 'OpConstant':
                constants[result] = args[1]
            elif op.startswith('OpType'):
                types[result] = (op, args)

    def scalar(type_id):
        op, args = types[type_id]
        if op == 'OpTypeFloat':
            return 'float', 1
        if op == 'OpTypeInt':
            return ('int' if args[1] == '1' else 'uint'), 1
        if op == 'OpTypeBool':
            return 'bool', 1
        if op == 'OpTypeVector':
            return scalar(args[0])[0], int(args[1])
        if op == 'OpTypeMatrix':
            return scalar(args[0])[0], int(args[1])
        return op, 1

    def deco(variable, kind):
        return next((d[1:] for d in decorations.get(variable, []) if d[0] == kind), None)

    reflection = dict(inputs=[], outputs=[], descriptors=[], errors=[])
    for variable, pointer, storage in variables:
        pointee = types[pointer][1][1]
        if storage in ('Input', 'Output'):
            if deco(variable, 'BuiltIn') is not None or pointee in member_builtin:
                continue
            count = 1
            while types[pointee][0] == 'OpTypeArray':
                count *= int(constants[types[pointee][1][1]]);pointee = types[pointee][1][0]
            if types[pointee][0] == 'OpTypeStruct':
                if pointee in member_builtin:
                    continue
                reflection['errors'].append(f'struct interface variable {names.get(variable, variable)}')
                continue
            location = deco(variable, 'Location')
            if deco(variable, 'Component') is not None:
                reflection['errors'].append(f'{names.get(variable)} has a component decoration')
            base, size = scalar(pointee)
            reflection['inputs' if storage == 'Input' else 'outputs'].append(dict(
                name=names.get(variable, variable), location=None if location is None else int(location[0]),
                count=count, base=base, size=size, flat=deco(variable, 'Flat') is not None))
        elif storage in ('Uniform', 'UniformConstant', 'StorageBuffer', 'PushConstant'):
            if storage in ('StorageBuffer', 'PushConstant'):
                reflection['errors'].append(f'{storage} {names.get(variable)} is not supported by core pipelines')
                continue
            if storage == 'Uniform':
                reflection['descriptors'].append((names.get(pointee, pointee), 'buffer'))
            else:
                image = pointee
                while types[image][0] == 'OpTypeArray':
                    image = types[image][1][0]
                op, args = types[image]
                kind = 'input_attachment' if op == 'OpTypeImage' and args[1] == 'SubpassData' else 'sampler'
                reflection['descriptors'].append((names.get(variable, variable), kind))
    return reflection


class Compiler:
    def __init__(self, workdir):
        self.workdir = Path(workdir)
        self.cache = {}
        self.lock = threading.Lock()

    def compile(self, source, stage, defines):
        key = hashlib.sha256((stage + '\0' + '\0'.join(sorted(defines)) + '\0' + source).encode()).hexdigest()
        with self.lock:
            entry = self.cache.get(key)
            owner = entry is None
            if owner:
                entry = self.cache[key] = concurrent.futures.Future()
        if not owner:
            return entry.result()
        try:
            result = self._compile(key, source, stage, defines)
        except BaseException as error:
            entry.set_exception(error)
            raise
        entry.set_result(result)
        return result

    def _compile(self, key, source, stage, defines):
        shader = self.workdir / f'{key}.{"vert" if stage == "vsh" else "frag"}'
        shader.write_text(source)
        binary = shader.with_suffix('.spv')
        command = ['glslangValidator', '-V', '--target-env', 'vulkan1.2', '--auto-map-bindings',
                   '-o', str(binary), *('-D' + define for define in defines), str(shader)]
        compiled = subprocess.run(command, capture_output=True, text=True)
        if compiled.returncode:
            log = [line.replace(str(shader), '<shader>') for line in (compiled.stdout + compiled.stderr).splitlines()
                   if 'ERROR' in line]
            result = dict(error='compile: ' + ' | '.join(log[:4]))
        else:
            validated = subprocess.run(['spirv-val', '--target-env', 'vulkan1.2', str(binary)],
                                       capture_output=True, text=True)
            if validated.returncode:
                result = dict(error='spirv-val: ' + (validated.stdout + validated.stderr).strip()[:400])
            else:
                disassembly = subprocess.run(['spirv-dis', '--raw-id', str(binary)], capture_output=True,
                                             text=True, check=True).stdout
                result = reflect(disassembly)
        return result


def check_pipeline(compiler, pack, family, pipeline, defines, groups, vertex_format):
    errors, results = [], {}
    for stage in ('vsh', 'fsh'):
        source, origin = pack.core(family, stage)
        try:
            expanded = pack.expand(source)
        except ValueError as error:
            return [f'{family}.{stage}: {error}']
        results[stage] = compiler.compile(expanded, stage, defines)
        if 'error' in results[stage]:
            errors.append(f'{family}.{stage} ({origin}): {results[stage]["error"]}')
    if errors:
        return errors
    for stage, reflection in results.items():
        errors += [f'{family}.{stage}: {error}' for error in reflection['errors']]
        for name, kind in reflection['descriptors']:
            expected = ('buffer' if name in UNIFORM_BUFFERS else
                        'input_attachment' if name in INPUT_ATTACHMENTS else 'sampler')
            if name not in groups:
                errors.append(f'{family}.{stage}: uniform {name} is not provided by this pipeline')
            elif kind != expected:
                errors.append(f'{family}.{stage}: uniform {name} is a {kind}, pipeline provides a {expected}')
    elements = FORMATS[vertex_format]
    used = {}
    for variable in results['vsh']['inputs']:
        name = variable['name']
        if name not in elements:
            errors.append(f'{family}.vsh: attribute {name} has no {vertex_format} vertex element')
            continue
        base, components = elements[name]
        if variable['base'] != base:
            errors.append(f'{family}.vsh: attribute {name} is {variable["base"]}, {vertex_format} supplies {base}')
        if variable['size'] > components:
            errors.append(f'{family}.vsh: attribute {name} needs {variable["size"]} components, format has {components}')
        if variable['location'] in used:
            errors.append(f'{family}.vsh: attributes {used[variable["location"]]} and {name} share a location')
        used[variable['location']] = name
    outputs = {}
    for variable in results['vsh']['outputs']:
        for offset in range(variable['count']):
            outputs[variable['location'] + offset] = variable
    for variable in results['fsh']['inputs']:
        for offset in range(variable['count']):
            location = variable['location'] + offset
            output = outputs.get(location)
            if output is None:
                errors.append(f'fragment input {variable["name"]} at location {location} has no vertex output')
            elif (output['base'], output['size'], output['flat']) != (variable['base'], variable['size'], variable['flat']):
                errors.append(f'location {location}: vertex {output["name"]} {output["base"]}{output["size"]}'
                              f'{" flat" if output["flat"] else ""} != fragment {variable["name"]} '
                              f'{variable["base"]}{variable["size"]}{" flat" if variable["flat"] else ""}')
    return errors


def check(path, compiler, all_families=False, jobs=None):
    pack = Pack(path)
    families = {family for family in ('entity', 'item', 'text', 'rendertype_outline')
                if path is None or all_families or pack.overrides_includes() or pack.overrides(family)}
    selected = [entry for entry in pipelines() if entry[0] in families]
    failures = {}
    with concurrent.futures.ThreadPoolExecutor(jobs or os.cpu_count()) as pool:
        futures = {pool.submit(check_pipeline, compiler, pack, *entry): entry for entry in selected}
        for future in concurrent.futures.as_completed(futures):
            errors = future.result()
            if errors:
                failures[futures[future][1]] = errors
    return dict(pack=str(path) if path else 'vanilla 26.4', families=sorted(families),
                pipelines=len(selected), failed=len(failures),
                failures=dict(sorted(failures.items())))


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('packs', nargs='*', type=Path, help='Resource pack zips or directories (none: vanilla)')
    parser.add_argument('--all-families', action='store_true',
                        help='Also check families the pack does not override (vanilla pairs)')
    parser.add_argument('--json', type=Path, help='Write the full report here')
    parser.add_argument('--jobs', type=int)
    args = parser.parse_args()
    for tool in ('glslangValidator', 'spirv-val', 'spirv-dis'):
        if shutil.which(tool) is None:
            parser.error(f'{tool} is required (glslang and SPIRV-Tools packages)')
    reports = []
    with tempfile.TemporaryDirectory(prefix='wsee-shader-check-') as workdir:
        compiler = Compiler(workdir)
        for path in args.packs or [None]:
            report = check(path, compiler, args.all_families, args.jobs)
            reports.append(report)
            status = 'PASS' if not report['failed'] else 'FAIL'
            print(f'{status} {report["pack"]}: {report["pipelines"]} pipelines '
                  f'({", ".join(report["families"]) or "no core shader overrides"}), {report["failed"]} failed')
            for pipeline, errors in report['failures'].items():
                for error in errors[:6]:
                    print(f'  {pipeline}: {error}')
                if len(errors) > 6:
                    print(f'  {pipeline}: ... {len(errors) - 6} more')
    if args.json:
        args.json.write_text(json.dumps(reports, indent=2))
    sys.exit(1 if any(report['failed'] for report in reports) else 0)


if __name__ == '__main__':
    main()
