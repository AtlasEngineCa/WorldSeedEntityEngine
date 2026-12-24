"""Merge the per-model copies of the bundle's vertex-shader code into one copy (pack load time).

The bundle gives every model its own tables and functions, prefixed ``g<N>_``, and picks between
them with ``if(nativeGeometry==N)`` chains. The functions of different models are the same code
with different numbers, so every table read becomes one read per model once a driver has inlined
the chains. Mesa's compile time is proportional to (table elements) x (places a table is read),
and both grow with the model count (11-model pack, Radeon 890M: 6433 elements, 13 microseconds
per element per read).

This rewrite keeps one copy of each function. Numbers that differ between models are read from a
small table indexed by ``nativeGeometry``; the tables of one kind are joined into one table with a
per-model offset, and identical tables are stored once. Functions that differ in more than numbers
stay separate and are chosen by model.

Measured with that pack on top of ``chunk_tables``, resource-pack load: RADV 10.4 s -> 6.9 s,
ANV (Arc A380) 13.5 s -> 9.0 s, Mesa OpenGL 30.7 s -> 20.6 s, NVIDIA (RTX 5060 Ti) unchanged, and
the same frame rate with 200 GPU models. The fragment shaders are left alone: merged, they load
about 3 s slower on NVIDIA and no faster on Mesa.

The result computes the same values. Every merged function is turned back into each model's
original text here, and the original and rewritten vertex shaders of that pack agree bit for bit
over every per-model function (transform feedback, 131072 vertices per model).

A source of another shape is returned unchanged. ``WSEE_MERGE_MODELS=0`` turns the rewrite off.
"""
from __future__ import annotations

import os
import sys
import re
from collections import defaultdict

from chunk_tables import _closing, _elements

_TOKEN = re.compile(
    r'[A-Za-z_]\w*'
    r'|(?:0[xX][0-9a-fA-F]+|\d+\.?\d*(?:[eE][-+]?\d+)?|\.\d+(?:[eE][-+]?\d+)?)[uUfF]?'
    r'|\s+|.',
    re.S,
)
_MODEL = re.compile(r'g(\d+)_(\w+)\Z')
# A model's table, function or global variable, declared in column 0.
_ITEM = re.compile(
    r'^(?P<const>const\s+)?(?P<type>\w+)\s+g(?P<model>\d+)_(?P<name>\w+)\s*(?P<next>\[\s*\]\s*=|\(|=|;)',
    re.M,
)
_CHAIN = re.compile(r'if\s*\(\s*nativeGeometry\s*==\s*(\d+)\s*\)\s*')
_SWITCH = re.compile(r'switch\s*\(\s*nativeGeometry\s*\)\s*\{')
_CASE = re.compile(r'\s*case\s+(\d+)\s*:')
_TYPES = {'float', 'int', 'uint', 'bool'} | {
    f'{prefix}{size}' for prefix in ('vec', 'ivec', 'uvec', 'bvec', 'mat') for size in (2, 3, 4)
}
_SELECTOR = 'nativeGeometry'


class _Unsupported(Exception):
    """The source does not have the shape this rewrite understands."""


def _tokens(text: str) -> list[str]:
    return _TOKEN.findall(text)


def _is_number(token: str) -> bool:
    return token[0].isdigit() or (token[0] == '.' and len(token) > 1 and token[1].isdigit())


def _number_type(token: str) -> str:
    if token[-1] in 'uU':
        return 'uint'
    hexadecimal = token[:2] in ('0x', '0X')
    if not hexadecimal and ('.' in token or 'e' in token or 'E' in token or token[-1] in 'fF'):
        return 'float'
    return 'int'


def _fixed_numbers(tokens: list[str]) -> set[int]:
    """Positions of numbers that must stay literal: case labels, array sizes, const declarations."""
    fixed: set[int] = set()
    previous: list[str] = []  # the last significant tokens
    statement_start, constant = True, False
    for index, token in enumerate(tokens):
        if token.isspace():
            continue
        if statement_start:
            constant = token == 'const'
            statement_start = False
        if _is_number(token):
            last = previous[-1] if previous else ''
            before = previous[-2] if len(previous) > 1 else ''
            earlier = previous[-3] if len(previous) > 2 else ''
            sized = last == '[' and (before in _TYPES or earlier in _TYPES)
            if constant or last == 'case' or sized:
                fixed.add(index)
        if token in ';{}':
            statement_start, constant = True, False
        previous = (previous + [token])[-3:]
    return fixed


class _Shader:
    def __init__(self, source: str):
        self.source = source
        self.tables: dict[str, dict[int, dict]] = defaultdict(dict)
        self.functions: dict[str, dict[int, dict]] = defaultdict(dict)
        self.globals: dict[str, dict[int, dict]] = defaultdict(dict)
        self.items: list[dict] = []
        self.declarations: list[str] = []  # joined tables, offsets, numbers, globals
        self.parameters: dict[tuple, str] = {}
        self.sets: dict[tuple, str] = {}
        self.bases: dict[str, dict[int, int]] = {}
        self.dynamic_bases: set[str] = set()
        self.groups: dict[str, list[dict]] = {}
        self.top = 0
        self.table_family: dict[tuple[str, int], str] = {}
        self.split_tables: set[str] = set()

    # -- reading ---------------------------------------------------------------------------

    def read(self) -> None:
        source = self.source
        position = 0
        for match in _ITEM.finditer(source):
            if match.start() < position:
                continue
            model, name, kind = int(match.group('model')), match.group('name'), match.group('next')
            item = dict(model=model, name=name, start=match.start(), type=match.group('type'),
                        const=bool(match.group('const')))
            if kind.startswith('['):
                constructor = re.compile(r'\s*(\w+)\s*\[\s*\]\s*\(').match(source, match.end())
                if constructor is None or constructor.group(1) != item['type']:
                    raise _Unsupported(f'table g{model}_{name}')
                close = _closing(source, constructor.end(), '(', ')')
                end = source.index(';', close) + 1
                if source[close:end - 1].strip():
                    raise _Unsupported(f'table g{model}_{name}')
                item.update(kind='table', elements=_elements(source[constructor.end():close - 1]))
                family = self.tables
            elif kind == '(':
                if item['const']:
                    raise _Unsupported(f'function g{model}_{name}')
                close = source.index(')', match.end())
                brace = re.compile(r'\s*\{').match(source, close + 1)
                if brace is None:
                    continue  # a prototype or a call, not a definition
                end = _closing(source, brace.end(), '{', '}')
                item.update(kind='function', signature=source[match.end():close],
                            body=source[brace.end() - 1:end])
                family = self.functions
            else:
                end = source.index(';', match.end() - 1) + 1
                item.update(kind='global', text=source[match.start():end])
                family = self.globals
            item['end'] = end
            if model in family[name]:
                raise _Unsupported(f'g{model}_{name} is declared twice')
            family[name][model] = item
            self.items.append(item)
            position = end
        # One name can be a vec2 table for one model and a vec3 table for another: a family per type.
        for name in list(self.tables):
            family = self.tables[name]
            kinds = sorted({item['type'] for item in family.values()})
            for model, item in family.items():
                self.table_family[(name, model)] = name if len(kinds) == 1 else f'{name}_{item["type"]}'
            if len(kinds) > 1:
                del self.tables[name]
                for model, item in family.items():
                    self.tables[f'{name}_{item["type"]}'][model] = item
                self.split_tables.add(name)
        names = [set(self.tables) | self.split_tables, set(self.functions), set(self.globals)]
        if names[0] & names[1] or names[0] & names[2] or names[1] & names[2]:
            raise _Unsupported('one name is used for two kinds of declaration')
        if self.items:
            self.top = max(item['model'] for item in self.items)

    # -- shared declarations ---------------------------------------------------------------

    def member(self, models) -> str:
        """A GLSL condition that is true when the current model is one of ``models``."""
        models = sorted(models)
        low, high = models[0], models[-1]
        if models == list(range(low, high + 1)):
            if low == high:
                return f'{_SELECTOR}=={low}'
            return f'({_SELECTOR}>={low}&&{_SELECTOR}<={high})'
        key = tuple(models)
        if key not in self.sets:
            name = f'wmSet{len(self.sets)}'
            flags = ','.join('1' if model in key else '0' for model in range(self.top + 1))
            self.declarations.append(f'const int {name}[]=int[]({flags});')
            self.sets[key] = name
        return f'({_SELECTOR}>=0&&{_SELECTOR}<={self.top}&&{self.sets[key]}[{_SELECTOR}]!=0)'

    def parameter(self, kind: str, values: dict[int, str]) -> str:
        """A table holding one number per model; models outside ``values`` get a filler."""
        filler = values[min(values)]
        row = tuple(values.get(model, filler) for model in range(self.top + 1))
        key = (kind, row)
        if key not in self.parameters:
            name = f'wmN{len(self.parameters)}'
            self.declarations.append(f'const {kind} {name}[]={kind}[]({",".join(row)});')
            self.parameters[key] = name
        return f'{self.parameters[key]}[{_SELECTOR}]'

    def join_tables(self) -> None:
        for name, family in self.tables.items():
            kinds = {(item['type'], item['const']) for item in family.values()}
            if len(kinds) != 1:
                raise _Unsupported(f'table {name} differs in type between models')
            (kind, const), = kinds
            joined: list[str] = []
            seen: dict[tuple, int] = {}
            bases: dict[int, int] = {}
            for model in sorted(family):
                elements = tuple(family[model]['elements'])
                if elements not in seen:
                    seen[elements] = len(joined)
                    joined.extend(elements)
                bases[model] = seen[elements]
                if tuple(joined[bases[model]:bases[model] + len(elements)]) != elements:
                    raise AssertionError(f'table {name} was joined wrongly')
            self.bases[name] = bases
            self.declarations.append(f'{"const " if const else ""}{kind} wm_{name}[]={kind}[]({",".join(joined)});')

    def offset_tables(self) -> list[str]:
        result = []
        for name in sorted(self.dynamic_bases):
            bases = self.bases[name]
            row = ','.join(str(bases.get(model, 0)) for model in range(self.top + 1))
            result.append(f'const int wm_{name}_o[]=int[]({row});')
        return result

    # -- rewriting -------------------------------------------------------------------------

    def render(self, tokens: list[str], models: list[int], numbers: dict[int, dict[int, str]],
               original: int | None = None) -> str:
        """The code for ``models`` (merged), or for one model in its original spelling.

        ``tokens`` are those of the first of ``models``; ``numbers`` maps the position of each
        number that differs to its spelling per model.
        """
        out: list[str] = []
        index = 0
        while index < len(tokens):
            token = tokens[index]
            index += 1
            if index - 1 in numbers:
                values = numbers[index - 1]
                if original is not None:
                    out.append(values[original])
                else:
                    out.append(self.parameter(_number_type(token), values))
                continue
            model_name = _MODEL.match(token)
            if model_name is None:
                out.append(token)
                continue
            name = model_name.group(2)
            if original is not None:
                out.append(f'g{original}_{name}')
                continue
            if name in self.functions or name in self.globals:
                out.append(f'wm_{name}')
                continue
            families = {self.table_family.get((name, model)) for model in models}
            if len(families) != 1 or None in families:
                raise _Unsupported(f'{token} is not one table for models {models}')
            name = families.pop()
            # A table read: name [ index ] -> wm_name [ offset + index ].
            bracket = index
            while bracket < len(tokens) and tokens[bracket].isspace():
                bracket += 1
            if bracket >= len(tokens) or tokens[bracket] != '[':
                raise _Unsupported(f'table {token} is used whole')
            depth, close = 1, bracket + 1
            while depth:
                depth += {'[': 1, ']': -1}.get(tokens[close], 0)
                close += 1
            inner_numbers = {position - bracket - 1: values for position, values in numbers.items()
                             if bracket < position < close - 1}
            inner = self.render(tokens[bracket + 1:close - 1], models, inner_numbers)
            bases = self.bases[name]
            if any(model not in bases for model in models):
                raise _Unsupported(f'table {name} is missing for a model that reads it')
            offsets = {bases[model] for model in models}
            if len(offsets) > 1:
                self.dynamic_bases.add(name)
                out.append(f'wm_{name}[wm_{name}_o[{_SELECTOR}]+int({inner})]')
            elif offsets == {0}:
                out.append(f'wm_{name}[{inner}]')
            else:
                out.append(f'wm_{name}[{offsets.pop()}+int({inner})]')
            index = close
        return ''.join(out)

    def key(self, tokens: list[str], model: int) -> tuple:
        """What two models' code must share to be merged: everything but the numbers."""
        fixed = _fixed_numbers(tokens)
        key = []
        for index, token in enumerate(tokens):
            name = _MODEL.match(token)
            if name is not None:
                if int(name.group(1)) != model:
                    raise _Unsupported(f'{token} is used by model {model}')
                key.append(('model', name.group(2), self.table_family.get((name.group(2), model))))
            elif _is_number(token) and index not in fixed:
                key.append(('number', _number_type(token)))
            else:
                key.append(token)
        return tuple(key)

    def group(self, texts: dict[int, str]) -> list[dict]:
        """Splits the models into groups whose text differs only in numbers."""
        by_key: dict[tuple, list[int]] = defaultdict(list)
        tokens = {model: _tokens(text) for model, text in texts.items()}
        for model in sorted(texts):
            by_key[self.key(tokens[model], model)].append(model)
        groups = []
        for key, models in by_key.items():
            first = tokens[models[0]]
            numbers = {}
            for index, part in enumerate(key):
                if isinstance(part, tuple) and part[0] == 'number':
                    values = {model: tokens[model][index] for model in models}
                    if len(set(values.values())) > 1:
                        numbers[index] = values
            for model in models:  # the merged code, read back for each model, is that model's code
                if self.render(first, models, numbers, original=model) != texts[model]:
                    raise AssertionError(f'model {model} does not survive merging')
            groups.append(dict(models=models, tokens=first, numbers=numbers))
        return groups

    def merge_functions(self) -> list[str]:
        """The merged functions, each after the functions it calls."""
        for name, family in self.functions.items():
            signatures = {(item['type'], re.sub(r'\s+', ' ', item['signature'].strip())) for item in family.values()}
            if len(signatures) != 1:
                raise _Unsupported(f'function {name} differs in signature between models')
            self.groups[name] = self.group({model: item['signature'] + ')' + item['body']
                                            for model, item in family.items()})
        order: list[str] = []
        state: dict[str, int] = {}

        def visit(name: str) -> None:
            if state.get(name) == 2:
                return
            if state.get(name) == 1:
                raise _Unsupported(f'function {name} is recursive')
            state[name] = 1
            for item in self.functions[name].values():
                for token in _tokens(item['body']):
                    called = _MODEL.match(token)
                    if called is not None and called.group(2) in self.functions and called.group(2) != name:
                        visit(called.group(2))
            state[name] = 2
            order.append(name)

        for item in self.items:  # the order the bundle declared them in
            if item['kind'] == 'function':
                visit(item['name'])

        result = []
        for name in order:
            family = self.functions[name]
            kind = next(iter(family.values()))['type']
            groups = self.groups[name]
            for group in groups:
                target = f'wm_{name}' if len(groups) == 1 else f'wm_{name}_{group["models"][0]}'
                result.append(f'{kind} {target}(' + self.render(group['tokens'], group['models'], group['numbers']))
            if len(groups) > 1:
                signature = next(iter(family.values()))['signature']
                arguments = ','.join(part.split()[-1] for part in signature.split(',') if part.strip())
                lines = [f'{kind} wm_{name}({signature}){{']
                for group in groups:
                    call = f'wm_{name}_{group["models"][0]}({arguments})'
                    condition = self.member(group['models'])
                    lines.append(f'if({condition}){{{call};return;}}' if kind == 'void' else f'if({condition})return {call};')
                lines.append('}' if kind == 'void' else f'return {kind}(0);}}')
                result.append('\n'.join(lines))
        return result

    def merge_globals(self) -> None:
        for name, family in self.globals.items():
            texts = {re.sub(rf'\bg{model}_', 'wm_', item['text']) for model, item in family.items()}
            if len(texts) != 1 or any(_MODEL.match(token) for text in texts for token in _tokens(text)):
                raise _Unsupported(f'global {name} differs between models')
            self.declarations.append(texts.pop())

    def dispatch(self, statements: list[tuple[int, str]]) -> str | None:
        """One statement for all the models, if their statements differ only in the model."""
        models = [model for model, _ in statements]
        if len(set(models)) != len(models):
            raise _Unsupported('a model is chosen twice')
        groups = self.group(dict(statements))
        if len(models) < 2 or len(groups) != 1 or groups[0]['numbers']:
            return None
        return f'if({self.member(models)})' + self.render(groups[0]['tokens'], models, {})

    def rewrite_tail(self, tail: str) -> str:
        """The code after the models' declarations, where a chain or a switch picks the model."""
        out: list[str] = []
        position = 0
        while True:
            chain, switch = _CHAIN.search(tail, position), _SWITCH.search(tail, position)
            if chain is None and switch is None:
                break
            if switch is not None and (chain is None or switch.start() < chain.start()):
                start, end = switch.start(), _closing(tail, switch.end(), '{', '}')
                statements, rest = [], ''
                at = switch.end()
                while True:
                    case = _CASE.match(tail, at)
                    if case is None:
                        break
                    body = case.end()
                    while tail[body].isspace():
                        body += 1
                    if tail[body] == '{':  # a block: it must end in a return, or the next case would run too
                        stop = _closing(tail, body + 1, '{', '}')
                        returns = re.search(r'[;{]\s*return\b[^;{}]*;\s*\}\Z', tail[body:stop]) is not None
                    else:
                        stop = tail.index(';', body) + 1
                        returns = tail[body:stop].startswith('return')
                    if not returns:
                        raise _Unsupported('a switch case does not return')
                    statements.append((int(case.group(1)), tail[body:stop]))
                    at = stop
                default = re.compile(r'\s*default\s*:').match(tail, at)
                if default is not None:
                    rest = tail[default.end():end - 1]
                elif tail[at:end - 1].strip():
                    raise _Unsupported('a switch over the model has an unknown part')
                merged = self.dispatch(statements) if statements else None
                if merged is not None:
                    replacement = '{' + merged + rest + '}'
                else:
                    cases = ''.join(f'case {model}:' + self.render(_tokens(statement), [model], {})
                                    for model, statement in statements)
                    replacement = tail[start:switch.end()] + cases + ('default:' + rest if default else '') + '}'
            else:
                start = at = chain.start()
                statements = []
                while True:
                    link = _CHAIN.match(tail, at)
                    if link is None:
                        break
                    body = link.end()
                    end = _closing(tail, body + 1, '{', '}') if tail[body] == '{' else tail.index(';', body) + 1
                    statements.append((int(link.group(1)), tail[body:end]))
                    at = end
                    while at < len(tail) and tail[at].isspace():
                        at += 1
                merged = self.dispatch(statements)
                if merged is None:  # different statements per model: keep the chain, with the merged names
                    merged = ''.join(f'if({_SELECTOR}=={model})' + self.render(_tokens(statement), [model], {})
                                     for model, statement in statements)
                replacement = merged + tail[end:at]
                end = at
            gap = tail[position:start]
            if any(_MODEL.match(token) for token in _tokens(gap + (rest if switch is not None and start == switch.start() else ''))):
                raise _Unsupported('a model is named where no model is chosen')
            out.append(gap + replacement)
            position = end
        rest = tail[position:]
        if any(_MODEL.match(token) for token in _tokens(rest)):
            raise _Unsupported('a model is named where no model is chosen')
        out.append(rest)
        return ''.join(out)

    def merged(self) -> str:
        self.read()
        if len({item['model'] for item in self.items}) < 2:
            return self.source
        source = self.source
        first, last = self.items[0]['start'], self.items[-1]['end']
        between: list[str] = []
        position = first
        for item in self.items:
            between.append(source[position:item['start']])
            position = item['end']
        kept = ''.join(between)
        if any(_MODEL.match(token) for token in _tokens(source[:first] + kept)):
            raise _Unsupported('a model is named between the models\' declarations')
        if re.search(r'^[ \t]*#', kept, re.M):
            raise _Unsupported('a preprocessor line splits the models\' declarations')
        self.join_tables()
        self.merge_globals()
        functions = self.merge_functions()
        tail = self.rewrite_tail(source[last:])
        declarations = self.declarations + self.offset_tables()
        kept = re.sub(r'\n{3,}', '\n\n', kept)
        return (source[:first] + '\n'.join(declarations) + '\n' + kept.strip('\n') + '\n'
                + '\n'.join(functions) + tail)


def merge_models(source: str, stage: str) -> str:
    """One copy of the vertex-shader code the bundle repeats per model.

    Returns the source itself for a fragment shader, and for a source of another shape.
    """
    if stage != 'vsh' or os.environ.get('WSEE_MERGE_MODELS') == '0':
        return source
    try:
        return _Shader(source).merged()
    except (_Unsupported, ValueError, IndexError) as reason:
        # Not merged is correct but slow to load: say so, or a pack quietly loses the merge.
        if len(set(re.findall(r'^\w+\s+g(\d+)_', source, re.M))) > 1:
            print(f'merge_models: the models\' vertex code was not merged: {reason!r}', file=sys.stderr)
        return source
