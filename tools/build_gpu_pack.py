#!/usr/bin/env python3
"""Build one GPU resource pack and render index from compiled WSEE models.

Runs the standard pipeline for every --model (export, runtime pack, outline pack) and
bundles the results. The output directory contains:

  resource-pack.zip            send to Windows/Linux clients (NVIDIA, AMD, Intel)
  resource-pack-apple.zip      send to macOS / Apple Silicon clients (MoltenVK Metal)
  render-pack.json             ModelEngine.loadRenderPack
  assets/model_mappings.json   ModelEngine.loadMappings (with assets/models)
"""
import argparse
import shutil
import subprocess
import sys
from pathlib import Path

TOOLS = Path(__file__).resolve().parent
# The decoder feature set every bundled model is built with.
FEATURES = ['--dense-history', '--sparse-native', '--bounded-native', '--committed-floor',
            '--indexed-native', '--packed-native-samples', '--piecewise-native',
            '--native-expressions', '--orbit-clock', '--playback-lag', '3']


def run(script, *arguments):
    subprocess.run([sys.executable, TOOLS / script, *map(str, arguments)], check=True,
                   stdout=subprocess.DEVNULL)


def main():
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--assets', type=Path, required=True,
                        help='PackBuilder output root: model_mappings.json, models/, resourcepack/')
    parser.add_argument('--model', action='append', required=True,
                        help='Model ID to render on the GPU, e.g. gem_golem.bbmodel (repeatable)')
    parser.add_argument('--cpu-model', action='append', default=[],
                        help='Model ID to ship as CPU-only, for RenderMode.CPU props (repeatable)')
    parser.add_argument('--out', type=Path, required=True, help='Output directory (replaced)')
    parser.add_argument('--channels', type=int, default=64,
                        help='Simultaneous GPU instances per model type (1..1024, default 64)')
    parser.add_argument('--scale', type=float, default=1.0, help='Compiled model scale (default 1)')
    parser.add_argument('--shader-target', choices=('default', 'apple', 'both'), default='both',
                        help='Shader pack variant(s) to emit (default: both)')
    parser.add_argument('--mode', choices=('auto', 'map-resident', 'inline'), default='auto',
                        help='Shader layout: auto uses map-resident O(1) shaders for >4 GPU models or GPU particles (default: auto)')
    parser.add_argument('--shader-model', action='append', default=[],
                        help='A --model to compile into the shaders: for the few models that appear in crowds. '
                             'Each one adds to the first load of the pack (repeatable)')
    parser.add_argument('--max-instances', action='append', default=[], metavar='MODEL=N',
                        help='Simultaneous GPU instances for one model instead of --channels (repeatable)')
    parser.add_argument('--overflow-budget-kb', type=int, default=96,
                        help='Max overflow fragment texture binary budget in KB for map-resident mode (default: 96)')
    args = parser.parse_args()

    assets, out = args.assets.resolve(), args.out.resolve()
    tiered = bool(args.shader_model or args.max_instances)
    if tiered and args.mode == 'inline':
        parser.error('--shader-model and --max-instances need the map-resident layout, not --mode inline')
    particles = any((assets / 'resourcepack').glob('assets/*/gpu_particles'))
    use_map_resident = args.mode == 'map-resident' or tiered or (args.mode == 'auto' and (len(args.model) > 4 or particles))
    if use_map_resident:
        cmd = [
            '--assets', assets,
            '--out', out,
            '--channels', args.channels,
            '--scale', args.scale,
            '--shader-target', args.shader_target,
            '--overflow-budget-kb', args.overflow_budget_kb,
        ]
        for model in args.model:
            cmd += ['--model', model]
        for model in args.cpu_model:
            cmd += ['--cpu-model', model]
        for model in args.shader_model:
            cmd += ['--shader-model', model]
        for item in args.max_instances:
            cmd += ['--max-instances', item]
        run('map_resident_bundle.py', *cmd)
        if args.shader_target == 'both':
            print(f'Wrote {out}/resource-pack.zip, {out}/resource-pack-apple.zip, and {out}/render-pack.json')
        else:
            print(f'Wrote {out}/resource-pack.zip and {out}/render-pack.json')
        return

    work = out.with_name(out.name + '-work')
    for directory in (out, work):
        if directory.exists():
            shutil.rmtree(directory)
    bundle = ['--out', out, '--channels', args.channels, '--asset-root', assets,
              '--shader-target', args.shader_target]
    for index, model in enumerate(args.model):
        base = work / str(index)
        print(f'[{index + 1}/{len(args.model)}] {model}', flush=True)
        run('export_runtime_model.py', '--root', assets, '--model', model,
            '--scale', args.scale, '--output', base / 'contract.json')
        run('build_gpu_map_pose_probe.py', '--model-contract', base / 'contract.json',
            '--asset-root', assets, '--out', base / 'runtime', '--channels', args.channels, *FEATURES)
        run('build_gpu_native_outline_pack.py', '--source', base / 'runtime',
            '--out', base / 'outline', '--channels', args.channels)
        bundle += ['--source', base / 'outline']
    for model in args.cpu_model:
        bundle += ['--cpu-model', model]
    run('build_gpu_native_bundle.py', *bundle)
    shutil.rmtree(work)
    if args.shader_target == 'both':
        print(f'Wrote {out}/resource-pack.zip, {out}/resource-pack-apple.zip, and {out}/render-pack.json')
    else:
        print(f'Wrote {out}/resource-pack.zip and {out}/render-pack.json')


if __name__ == '__main__':
    try:
        main()
    except subprocess.CalledProcessError as error:
        sys.exit(f'GPU pack build failed in {Path(error.cmd[1]).name} (see the message above).')
