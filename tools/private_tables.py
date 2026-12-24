"""Emit generated lookup tables as private globals (NVIDIA/Mesa) or const arrays (Apple/MoltenVK).

The pack's shaders carry model data (cubes, UVs, textures, palette tables) in global
``const`` arrays that are indexed with per-vertex or per-pixel values. The 26.4 client compiles
GLSL to SPIR-V with glslang, which turns every dynamically indexed constant array into a
function-local variable with a constant initializer:
- NVIDIA's Vulkan driver does not fold those function-local copies, dropping FPS by ~7-10x;
  emitting global arrays without ``const`` creates SPIR-V ``Private`` variables that NVIDIA
  maps directly to its constant cache.
- Apple Silicon / MoltenVK (SPIRV-Cross -> Metal) has the exact inverse behavior: ``Private``
  globals with runtime ``OpStore`` initializers spill into per-thread Metal ``thread`` stack
  (~30x slower), whereas ``const`` arrays promote directly to Metal ``constant`` memory.
- Mesa (Intel Arc ANV and AMD RADV) compiles both forms at identical full speed.
"""
from __future__ import annotations

import re

# Global array declarations start in column 0: "const uvec4 name[]=..." or "const vec4[] name = ...".
_ARRAY = re.compile(
    r'^const\s+(?:(?P<type1>\w+)\s+(?P<name1>\w+)\s*\[\s*\d*\s*\]|(?P<type2>\w+)\s*\[\s*\d*\s*\]\s+(?P<name2>\w+))\s*=',
    re.M,
)
# Global non-const static array declarations (column 0, excluding layout/in/out/uniform/const qualifiers).
_NON_CONST_ARRAY = re.compile(
    r'^(?!(?:const|uniform|in|out|layout|buffer|shared)\b)'
    r'(?:(?P<type1>uvec[234]|ivec[234]|vec[234]|mat[234]|int|uint|float|bool)\s+(?P<name1>\w+)\s*\[\s*\d*\s*\]'
    r'|(?P<type2>uvec[234]|ivec[234]|vec[234]|mat[234]|int|uint|float|bool)\s*\[\s*\d*\s*\]\s+(?P<name2>\w+))\s*=',
    re.M,
)
# Other global constants: their initializers must stay constant expressions.
_CONSTANT = re.compile(r'^const\s+[^;]*;', re.M)


_IDENT = re.compile(r'\b[A-Za-z_]\w*\b')


def const_tables(source: str) -> str:
    """Ensures global static lookup arrays carry ``const`` (required for Metal constant memory)."""
    return _NON_CONST_ARRAY.sub(lambda match: f'const {match.group(0)}', source)


def private_tables(source: str) -> str:
    """Drops ``const`` from global array declarations that no other global constant reads."""
    arrays = {match.group('name1') or match.group('name2'): match for match in _ARRAY.finditer(source)}
    if not arrays:
        return source
    array_names = set(arrays)
    keep: set[str] = set()
    for declaration in _CONSTANT.finditer(source):
        text = declaration.group(0)
        own = _ARRAY.match(text)
        own_name = (own.group('name1') or own.group('name2')) if own else None
        # Only inspect identifiers in the initializer (after '='); O(len(text)) instead of O(N^2).
        eq = text.find('=')
        if eq < 0:
            continue
        refs = array_names.intersection(_IDENT.findall(text, eq + 1))
        if own_name is not None:
            refs.discard(own_name)
        keep.update(refs)
    # Keeping one array const can make the arrays its initializer reads constant too.
    queue = list(keep)
    while queue:
        name = queue.pop()
        start = arrays[name].end()
        end = source.index(';', start)
        for other in array_names.intersection(_IDENT.findall(source, start, end)):
            if other not in keep:
                keep.add(other)
                queue.append(other)

    def replace(match: re.Match[str]) -> str:
        name = match.group('name1') or match.group('name2')
        return match.group(0) if name in keep else match.group(0)[len('const'):].lstrip()

    return _ARRAY.sub(replace, source)
