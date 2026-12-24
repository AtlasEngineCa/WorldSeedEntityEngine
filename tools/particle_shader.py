"""Puts ParticleEmitter's GPU particles into the text shader.

A resource pack that holds them carries the pieces of shader in ``assets/<namespace>/gpu_particles``
(``GpuParticleAtlas.writeResourcePack``). WSEE changes the same shader, so it adds them itself.
"""
from pathlib import Path

from vanilla_shaders import core_source

SAMPLER = 'uniform sampler2D Sampler0;\n'


def patch(source, old, new):
    if source.count(old) != 1:
        raise ValueError(f'expected one {old!r} in the text shader')
    return source.replace(old, new)


def merge(vertex, fragment, pieces):
    """``pieces`` maps vertex_head, vertex_body, vertex_main and fragment_body to their source."""
    head = pieces['vertex_head'].replace(SAMPLER, '') if SAMPLER in vertex else pieces['vertex_head']
    transforms = '#include <minecraft:dynamictransforms.glsl>'
    vertex = patch(vertex, transforms, head + transforms)
    vertex = patch(vertex, 'void main() {', pieces['vertex_body'] + 'void main() {')
    end = vertex.rindex('}')
    vertex = vertex[:end] + pieces['vertex_main'] + vertex[end:]
    colour = 'vec4 calculateFinalColor(vec4 color) {'
    fragment = patch(fragment, colour, pieces['fragment_body'] + colour)
    shaded = 'vec4 color = texColor * vertexColor * ColorModulator;'
    return vertex, patch(fragment, shaded, f'''{shaded}
    #ifdef GPU_PARTICLES
    if(fxA.z>=0)color=fxColor();
    #endif''')


def add_particles(generated, resourcepack):
    """Adds the particles to ``generated['text.vsh']`` and ``['text.fsh']`` if the resource pack has any."""
    found = sorted(Path(resourcepack).glob('assets/*/gpu_particles/vertex_head.glsl'))
    if not found:
        return
    pieces = {name: (found[0].parent / f'{name}.glsl').read_text()
              for name in ('vertex_head', 'vertex_body', 'vertex_main', 'fragment_body')}
    generated['text.vsh'], generated['text.fsh'] = merge(
        generated['text.vsh'], generated.get('text.fsh') or core_source('text.fsh'), pieces)
