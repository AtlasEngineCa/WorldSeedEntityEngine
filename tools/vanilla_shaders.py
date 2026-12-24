"""Vanilla 26.4 shader sources and the resource-pack shader contract shared by the GPU pack builders.

Minecraft 26.4 compiles core shaders with shaderc for Vulkan 1.2 (also on its OpenGL
backend, via SPIRV-Cross). Compared with 26.2 that means:

* ``#include <minecraft:x.glsl>`` replaces ``#moj_import``;
* every user ``in``/``out`` needs ``layout(location = N)``, which ``#version 330`` only
  allows with ``GL_ARB_separate_shader_objects``;
* vertex outputs and fragment inputs are matched by location, type and ``flat``;
* every declared uniform/sampler, even an unused one, must be provided by the pipeline.

``finalize`` applies the first three mechanically to generated shaders. Uniform guards are
the generators' responsibility; ``check_shaders_26_4.py`` verifies all of it per pipeline.
"""
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
VANILLA = ROOT / 'tools/vanilla-26.4'
SHADERS = VANILLA / 'assets/minecraft/shaders'
VERSION = json.loads((VANILLA / 'version.json').read_text())
PACK_FORMAT = VERSION['resource_pack_format']
SEPARATE_SHADER_OBJECTS = '#extension GL_ARB_separate_shader_objects : require'

# Vanilla 26.4 interface locations (shaders/core/*.vsh). Custom WSEE varyings use slots above
# every vanilla varying of the same shader family, so patched shaders never alias them.
INPUTS = {
    'entity': dict(Position=0, Color=1, UV0=2, UV1=3, UV2=4, Normal=5),
    'item': dict(Position=0, Color=1, UV0=2, UV1=3, UV2=4, UV3=5, Normal=6),
    'rendertype_outline': dict(Position=0, Color=1, UV0=2),
    'text': dict(Position=0, Color=1, UV0=2, UV2=3),
}
VARYINGS = {
    'entity': dict(sphericalVertexDistance=0, cylindricalVertexDistance=1, vertexPerFaceColorBack=2,
                   vertexColor=2, vertexPerFaceColorFront=3, lightMapColor=4, overlayColor=5,
                   texCoord0=6, texCoordGlint=7, mapTex0=11, mapTex1=12, mapTex2=15),
    'item': dict(sphericalVertexDistance=0, cylindricalVertexDistance=1, vertexColor=2, lightMapColor=3,
                 overlayColor=4, texCoord0=5, texCoordGlint=6),
    'rendertype_outline': dict(vertexColor=0, texCoord0=1, mapTex0=13, mapTex1=14, mapTex2=15),
    'text': dict(sphericalVertexDistance=0, cylindricalVertexDistance=1, vertexColor=2, texCoord0=3),
}
CUSTOM_VARYINGS = dict(wseeHit=7, mapRuntime=8, mapHit=9, nativeGeometry=10, outlineCorner=11, outlineCube=12,
                       playerPart=13, playerSlim=14, mapTexInfo=15)
FRAGMENT_OUTPUTS = dict(fragColor=0)
_DECLARATION = re.compile(r'(^|;)([ \t]*)((?:flat[ \t]+)?)(in|out)[ \t]+(\w+)[ \t]+(\w+)[ \t]*;', re.M)


def _require_shader(path):
    if not path.is_file():
        raise FileNotFoundError(
            f"Missing vanilla Minecraft 26.4.1 shader: {path}\n"
            "Extract vanilla shaders from your local Minecraft 26.4.1 client jar first:\n"
            "  python3 tools/extract_vanilla_shaders.py --jar /path/to/26.4.1.jar"
        )
    return path.read_text()


def core_source(name):
    """Vanilla shaders/core/<name> source, e.g. ``entity.vsh``."""
    return _require_shader(SHADERS / 'core' / name)


def pack_mcmeta(description):
    return json.dumps({'pack': {'min_format': PACK_FORMAT, 'max_format': PACK_FORMAT,
                                'description': description}}, separators=(',', ':'))


def _location(family, stage, direction, name):
    if stage == 'vsh' and direction == 'in':
        table = INPUTS[family]
    elif stage == 'fsh' and direction == 'out':
        table = FRAGMENT_OUTPUTS
    else:
        table = {**VARYINGS[family], **CUSTOM_VARYINGS}
        if family != 'item' and name == 'wseeHit':
            raise ValueError('wseeHit is reserved for item shaders')
    if name not in table:
        raise ValueError(f'No 26.4 location assigned for {family}.{stage} {direction} {name}')
    return table[name]


def finalize(source, family, stage):
    """Apply the 26.4 include, extension and explicit-location rules to a generated shader."""
    if family not in INPUTS or stage not in ('vsh', 'fsh'):
        raise ValueError(f'Unknown shader {family}.{stage}')
    source = source.replace('#moj_import', '#include')
    lines = [line for line in source.split('\n') if line.strip() != SEPARATE_SHADER_OBJECTS]
    if not lines[0].startswith('#version'):
        raise ValueError('Shader must start with #version')
    lines.insert(1, SEPARATE_SHADER_OBJECTS)
    source = '\n'.join(lines)

    def locate(match):
        start, indent, flat, direction, kind, name = match.groups()
        location = _location(family, stage, direction, name)
        return f'{start}{indent}layout(location = {location}) {flat}{direction} {kind} {name};'

    previous = None
    while previous != source:  # Adjacent declarations share their ';' separator.
        previous, source = source, _DECLARATION.sub(locate, source)
    return source
