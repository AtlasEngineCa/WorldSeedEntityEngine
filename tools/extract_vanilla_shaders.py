#!/usr/bin/env python3
"""Copy the vanilla shader sources the GPU pack generators patch out of a client jar.

The generators patch vanilla core shaders instead of hand-maintaining copies, so a new
Minecraft version only needs this extraction plus a re-run of check_shaders_26_4.py.

    python3 tools/extract_vanilla_shaders.py --jar ~/.minecraft/versions/26.4.1/26.4.1.jar
"""
import argparse
import json
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
CORE = [f'{name}.{stage}' for name in ('entity', 'item', 'text', 'rendertype_outline') for stage in ('vsh', 'fsh')]


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--jar', type=Path, required=True, help='Official Minecraft client jar')
    parser.add_argument('--out', type=Path, default=ROOT / 'tools/vanilla-26.4')
    args = parser.parse_args()
    with zipfile.ZipFile(args.jar) as jar:
        version = json.loads(jar.read('version.json'))
        names = set(jar.namelist())
        wanted = [f'assets/minecraft/shaders/core/{name}' for name in CORE]
        wanted += sorted(name for name in names
                         if name.startswith('assets/minecraft/shaders/include/') and name.endswith('.glsl'))
        missing = [name for name in wanted if name not in names]
        if missing:
            raise SystemExit(f'{args.jar} lacks {missing}')
        for name in wanted:
            target = args.out / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(jar.read(name))
    (args.out / 'version.json').write_text(json.dumps(
        dict(id=version['id'], resource_pack_format=version['pack_version']['resource_major']), indent=2) + '\n')
    print(f'Extracted {len(wanted)} shader files for {version["id"]} into {args.out}')


if __name__ == '__main__':
    main()
