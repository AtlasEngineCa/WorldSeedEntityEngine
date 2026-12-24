"""How many bytes a model's animations need for one tick of motion.

The number of bones alone does not tell: a rig of 28 bones that all turn on three axes needs
more than one of 48 where half of them rest. The server rounds a pose that does not fit its slot,
which shows as jerky motion. The layout of a pose is in NativePoseEncoder.java.
"""
from __future__ import annotations

import json
import sys
from pathlib import Path
from typing import Any

# Slot header, bone count, root frames with the carrier's origin, and the bound of the radius.
FIXED_BYTES = 36 + 2 + 55 + 3
# A channel that moves in a straight line: its start and its end, three digits each.
AXIS_BYTES = 6
# The modes of a bone's channels, and its entry in the directory.
BONE_BYTES = 4 + 2
# The largest slot there is: RuntimePoseTransport.SLOT_BYTES.
MAX_BYTES = 2048


def _changed_axes(channel: Any, rest: float) -> set[int]:
    """The axes that have any other value than the bone at rest."""
    changed: set[int] = set()

    def visit(value: Any) -> None:
        if isinstance(value, dict):
            if value.keys() & {'x', 'y', 'z'}:
                axes = [value.get(axis, rest) for axis in 'xyz']
            else:
                for key, item in value.items():
                    if key != 'lerp_mode':
                        visit(item)
                return
        elif isinstance(value, list):
            if any(isinstance(item, (dict, list)) for item in value):
                for item in value:
                    visit(item)
                return
            axes = value
        else:
            axes = [value] * 3
        for axis, number in enumerate(axes[:3]):
            try:
                if abs(float(number) - rest) > 1e-6:
                    changed.add(axis)
            except (TypeError, ValueError):  # an expression
                changed.add(axis)

    visit(channel)
    return changed


def pose_bytes(assets: Path, model_id: str) -> int:
    """The bytes of a tick in which everything moves that any clip moves.

    A change from one clip to another moves the axes of both, also those that each clip only holds.
    """
    path = Path(assets) / 'models' / model_id / 'model.animation.json'
    if not path.is_file():
        return FIXED_BYTES
    axes: dict[str, set[tuple[str, int]]] = {}
    for clip in (json.loads(path.read_text()).get('animations') or {}).values():
        for bone, channels in (clip.get('bones') or {}).items():
            for name, rest in (('position', 0.0), ('rotation', 0.0), ('scale', 1.0)):
                if name in channels:
                    axes.setdefault(bone, set()).update((name, axis) for axis in _changed_axes(channels[name], rest))
    return FIXED_BYTES + sum(BONE_BYTES + AXIS_BYTES * len(moving) for moving in axes.values() if moving)


def checked_pose_bytes(assets: Path, model_id: str) -> int:
    """The same, with a warning when it is more than any slot holds."""
    size = pose_bytes(assets, model_id)
    if size > MAX_BYTES:
        print(
            f'WARNING: {model_id} can need {size:,} bytes for one tick of motion, and a GPU model has room for '
            f'{MAX_BYTES:,}. When all its bones move at once, their poses are rounded and its motion can look jerky. '
            f'Animate fewer bones or axes, or render it on the CPU.',
            file=sys.stderr,
        )
    return size
