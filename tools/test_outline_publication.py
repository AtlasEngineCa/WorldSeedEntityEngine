import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from build_gpu_native_outline_pack import publish_outline


class OutlinePublicationTest(unittest.TestCase):
    def test_failed_install_restores_previous_pack_and_allows_retry(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            source = root / 'source'
            target = root / 'outline'
            source.mkdir()
            target.mkdir()
            (target / 'pack').mkdir()
            (target / 'pack/old-item').touch()
            manifest = json.dumps({'native_outline': True})
            (target / 'runtime_manifest.json').write_text(manifest)
            (target / 'capture.json').touch()

            def build(source, output, destination, args):
                (output / 'pack').mkdir(parents=True)
                (output / 'pack/new-item').touch()
                (output / 'runtime_manifest.json').write_text(manifest)
                return 12, True

            rename = Path.rename

            def fail_final_install(path, to):
                if path.parent.name == 'new' and path.name == 'runtime_manifest.json':
                    raise OSError('simulated publication failure')
                return rename(path, to)

            with patch('build_gpu_native_outline_pack.build_outline', build):
                with patch.object(Path, 'rename', fail_final_install):
                    with self.assertRaisesRegex(OSError, 'publication failure'):
                        publish_outline(source, target, None)
                self.assertTrue((target / 'pack/old-item').exists())
                self.assertEqual((target / 'runtime_manifest.json').read_text(), manifest)
                self.assertEqual(publish_outline(source, target, None), (12, True))
            self.assertTrue((target / 'capture.json').exists())
            self.assertTrue((target / 'pack/new-item').exists())
            self.assertFalse((target / 'pack/old-item').exists())
