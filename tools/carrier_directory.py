"""Exact sparse UV directory for outline carriers; normal-pass lookup stays unchanged."""
from functools import lru_cache
import re


@lru_cache(maxsize=16)
def _pack(values):
    entries = [(key, value) for key, value in enumerate(values) if value]
    # This is the fixed copper-golem UV contract. Preserve unfamiliar formats.
    if len(values) != 4228 or not entries or max(values) >= 1024:
        return None
    size = 1
    while size < len(entries):
        size *= 2
    while size < len(values) // 2:
        for shift in range(1, 13):
            for multiplier in range(1, 4096, 2):
                slots = [((key * multiplier) ^ (key >> shift)) & (size - 1) for key, _ in entries]
                if len(set(slots)) != len(slots):
                    continue
                packed = [0] * size
                for slot, (key, value) in zip(slots, entries):
                    packed[slot] = ((key + 1) << 10) | value
                # A matching tag is required even for empty original entries.
                for key, expected in enumerate(values):
                    word = packed[((key * multiplier) ^ (key >> shift)) & (size - 1)]
                    actual = word & 1023 if word >> 10 == key + 1 else 0
                    if actual != expected:
                        raise AssertionError('Carrier directory encoding changed a lookup')
                return tuple(packed), multiplier, shift
        size *= 2
    return None


def compact_outline_directory(source):
    """Rewrite only recognized dense lookups, leaving other contracts untouched."""
    pattern = re.compile(r'^const uvec4 ((?:(?:shared|g\d+)_)?outlineDirectory)\[\]=(.*);\n', re.M)
    # Only fold literal tables. Extracting numeric tokens from an expression
    # such as "1u << 2" would silently change its value in the packed lookup.
    literal = r'\d+u'
    vector = rf'uvec4\({literal}(?:,{literal}){{3}}\)'
    table = re.compile(rf'uvec4\[\]\({vector}(?:,{vector})*\)')
    for match in reversed(list(pattern.finditer(source))):
        name = match[1]
        old = f'uint directory={name}[key/4][key%4];'
        if old not in source or not table.fullmatch(match[2]):
            continue
        packed = _pack(tuple(int(v) for v in re.findall(r'\b(\d+)u', match[2])))
        if packed is None:
            continue
        values, multiplier, shift = packed
        declaration = f'const uvec4 {name}[]=uvec4[](' + ','.join(
            'uvec4(' + ','.join(f'{v}u' for v in values[i:i+4]) + ')' for i in range(0, len(values), 4)) + ');\n'
        source = source[:match.start()] + declaration + source[match.end():]
        new = (f'int hashKey=((key*{multiplier})^(key>>{shift}))&{len(values)-1};'
               f'uint hashWord={name}[hashKey/4][hashKey%4];'
               'uint directory=(hashWord>>10u)==uint(key+1)?hashWord&1023u:0u;')
        source = source.replace(old, new)
    return source
