import json
import tempfile
import unittest
from pathlib import Path

from pose_size import AXIS_BYTES, BONE_BYTES, FIXED_BYTES, pose_bytes


class PoseSizeTest(unittest.TestCase):
    def size(self, *clips):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / 'models/a.bbmodel/model.animation.json'
            path.parent.mkdir(parents=True)
            path.write_text(json.dumps({'animations': {str(i): {'bones': clip} for i, clip in enumerate(clips)}}))
            return pose_bytes(Path(folder), 'a.bbmodel')

    @staticmethod
    def keys(*values):
        return {str(i): {'post': [dict(zip('xyz', map(str, v)))], 'lerp_mode': 'linear'} for i, v in enumerate(values)}

    def test_only_axes_that_leave_their_rest_count(self):
        self.assertEqual(self.size({}), FIXED_BYTES)
        self.assertEqual(self.size({'a': {'rotation': self.keys((0, 0, 0), ('-0', 0, 0)), 'scale': self.keys((1, 1, 1))}}), FIXED_BYTES)
        self.assertEqual(self.size({'a': {'rotation': self.keys((0, 0, 0), (5, 0, 'math.sin(query.anim_time)'))}}),
                         FIXED_BYTES + BONE_BYTES + 2 * AXIS_BYTES)

    def test_a_change_between_clips_moves_the_axes_of_both(self):
        self.assertEqual(self.size({'a': {'rotation': self.keys((5, 0, 0))}}, {'a': {'position': self.keys((0, 1, 0))}}),
                         FIXED_BYTES + BONE_BYTES + 2 * AXIS_BYTES)

    def test_plain_values(self):
        self.assertEqual(self.size({'a': {'rotation': {'0.0': [0, 0, 0], '0.5': [0, 9, 0]}, 'scale': 2}}),
                         FIXED_BYTES + BONE_BYTES + 4 * AXIS_BYTES)


if __name__ == '__main__':
    unittest.main()
