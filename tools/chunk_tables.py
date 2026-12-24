"""Split large lookup tables into small arrays read through a switch (NVIDIA load time and VRAM).

The 26.4 client compiles GLSL with glslang at -O0, which stores every global table into
per-invocation memory at the start of ``main``. Drivers have to recover the constant data
themselves, and how well they do depends on the size of each array (measured on an RTX 5060 Ti,
driver 595.84, with an 11-model pack; ``vkCreateGraphicsPipelines`` is where the load time goes):

- A fragment shader with any table above 256 bytes makes NVIDIA reserve per-invocation storage
  for it: 3.2 GB of VRAM for 72 KB of tables, allocated when the pipeline is created and never
  released. With every table at 256 bytes or less the pipeline costs no extra VRAM.
- Pipeline compile time grows faster than the size of an array. Vertex tables in 4 KB pieces
  compile about a third faster than whole tables (23 s -> 15 s); much smaller pieces are slower
  again because of the switches.
- Mesa (ANV, RADV) turns whole tables into constant data either way and loses about a second
  to the switches.

So fragment tables are cut to 256 bytes and vertex tables to 4 KB. ``WSEE_TABLE_CHUNK_BYTES``
(``<fragment>,<vertex>``, 0 keeps a stage's tables whole) overrides this for measurements.
"""
from __future__ import annotations

import os
import re

FRAGMENT_BYTES = 256
VERTEX_BYTES = 4096

_SIZES = {'float': 4, 'int': 4, 'uint': 4, 'bool': 4}
for _prefix in ('vec', 'ivec', 'uvec'):
    for _n in (2, 3, 4):
        _SIZES[f'{_prefix}{_n}'] = 4 * _n

# A global table in column 0 that is not const: "uvec4 name[]=uvec4[](" or "uvec4[] name = uvec4[](".
_TABLE = re.compile(
    r'^(?:(?P<type1>\w+)\s+(?P<name1>\w+)\s*\[\s*\d*\s*\]|(?P<type2>\w+)\s*\[\s*\d*\s*\]\s+(?P<name2>\w+))'
    + r'\s*=\s*(?P<ctor>\w+)\s*\[\s*\d*\s*\]\s*\(',
    re.M,
)
_ASSIGNMENT = re.compile(r'\s*(?:[-+*/%&|^]|<<|>>)?=(?!=)|\s*(?:\+\+|--)')


def _limits() -> tuple[int, int]:
    override = os.environ.get('WSEE_TABLE_CHUNK_BYTES')
    if not override:
        return FRAGMENT_BYTES, VERTEX_BYTES
    fragment, vertex = (int(value) for value in override.split(','))
    return fragment, vertex


def _closing(source: str, start: int, opening: str, closing: str) -> int:
    """Index just past the bracket that closes the one opened before ``start``."""
    depth = 1
    index = start
    while depth:
        char = source[index]
        if char == opening:
            depth += 1
        elif char == closing:
            depth -= 1
        index += 1
    return index


def _elements(body: str) -> list[str]:
    result, depth, start = [], 0, 0
    for index, char in enumerate(body):
        if char == '(':
            depth += 1
        elif char == ')':
            depth -= 1
        elif char == ',' and depth == 0:
            result.append(body[start:index])
            start = index + 1
    result.append(body[start:])
    return [element.strip() for element in result]


def _read_only(source: str, name: str, declaration: tuple[int, int]) -> bool:
    """True if every other use of ``name`` reads one element: ``name[index]`` and no assignment."""
    for match in re.finditer(r'\b' + re.escape(name) + r'\b', source):
        if declaration[0] <= match.start() < declaration[1]:
            continue
        rest = source[match.end():].lstrip()
        if not rest.startswith('['):
            return False
        end = _closing(source, source.index('[', match.end()) + 1, '[', ']')
        # Further indices and swizzles select part of the element; a write to any of them counts.
        while True:
            if source[end:end + 1] == '[':
                end = _closing(source, end + 1, '[', ']')
                continue
            member = re.compile(r'\.\w+').match(source, end)
            if member is None:
                break
            end = member.end()
        if _ASSIGNMENT.match(source, end):
            return False
    return True


def chunk_tables(source: str, stage: str) -> str:
    """Splits the read-only global tables of a ``vsh`` or ``fsh`` source that exceed the stage's size."""
    fragment, vertex = _limits()
    limit = fragment if stage == 'fsh' else vertex
    if limit <= 0:
        return source
    tables = []
    for match in _TABLE.finditer(source):
        kind = match.group('type1') or match.group('type2')
        name = match.group('name1') or match.group('name2')
        if kind not in _SIZES or match.group('ctor') != kind:
            continue
        end = _closing(source, match.end(), '(', ')')
        semicolon = source.index(';', end)
        if source[end:semicolon].strip():
            continue
        # The largest power of two that fits, so the switch selector is a shift.
        per_chunk = 1 << max(0, (limit // _SIZES[kind]).bit_length() - 1)
        elements = _elements(source[match.end():end - 1])
        if len(elements) <= per_chunk or not _read_only(source, name, (match.start(), semicolon + 1)):
            continue
        tables.append((match.start(), semicolon + 1, kind, name, elements, per_chunk))
    if not tables:
        return source

    pieces, position = [], 0
    for start, end, kind, name, elements, per_chunk in tables:
        shift = per_chunk.bit_length() - 1
        chunks = [elements[index:index + per_chunk] for index in range(0, len(elements), per_chunk)]
        lines = [f'{kind} {name}_c{number}[]={kind}[]({",".join(chunk)});' for number, chunk in enumerate(chunks)]
        cases = ''.join(
            f'case {number}u:return {name}_c{number}[i&{per_chunk - 1}u];' for number in range(len(chunks))
        )
        lines.append(f'{kind} {name}_at(uint i){{switch(i>>{shift}u){{{cases}default:return {kind}(0);}}}}')
        pieces.append(source[position:start] + '\n'.join(lines))
        position = end
    source = ''.join(pieces) + source[position:]

    for *_, name, _elements_, _per_chunk in tables:
        pattern = re.compile(r'\b' + re.escape(name) + r'\s*\[')
        pieces, position = [], 0
        while True:
            match = pattern.search(source, position)
            if match is None:
                pieces.append(source[position:])
                break
            end = _closing(source, match.end(), '[', ']')
            pieces.append(source[position:match.start()] + f'{name}_at(uint({source[match.end():end - 1]}))')
            position = end
        source = ''.join(pieces)
    return source
