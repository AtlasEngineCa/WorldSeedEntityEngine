import tempfile
import unittest
from pathlib import Path

from particle_shader import add_particles

VERTEX = 'uniform sampler2D Sampler0;\n#include <minecraft:dynamictransforms.glsl>\nvoid main() {\n    x();\n}\n'
FRAGMENT = ('vec4 calculateFinalColor(vec4 color) {\n}\nvoid main() {\n'
            '    vec4 color = texColor * vertexColor * ColorModulator;\n}\n')


class ParticleShaderTest(unittest.TestCase):
    def test_only_a_pack_with_particles_changes_the_shader(self):
        with tempfile.TemporaryDirectory() as tmp:
            generated = {'text.vsh': VERTEX, 'text.fsh': FRAGMENT}
            add_particles(generated, tmp)
            self.assertEqual({'text.vsh': VERTEX, 'text.fsh': FRAGMENT}, generated)

            pieces = Path(tmp) / 'assets/mygame/gpu_particles'
            pieces.mkdir(parents=True)
            for name, source in dict(vertex_head='uniform sampler2D Sampler0;\nHEAD\n', vertex_body='BODY\n',
                                     vertex_main='MAIN\n', fragment_body='COLOUR\n').items():
                (pieces / f'{name}.glsl').write_text(source)
            add_particles(generated, tmp)
            vertex = generated['text.vsh']
            self.assertEqual(1, vertex.count('uniform sampler2D Sampler0;'))
            self.assertLess(vertex.index('HEAD'), vertex.index('BODY'))
            self.assertTrue(vertex.rstrip().endswith('MAIN\n}'))
            self.assertIn('COLOUR', generated['text.fsh'])
            self.assertIn('fxColor()', generated['text.fsh'])


if __name__ == '__main__':
    unittest.main()
