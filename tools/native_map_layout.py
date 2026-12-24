"""Resource-pack side of RuntimePoseTransport's map layout, in map pixels."""
from dataclasses import dataclass

MAP_WIDTH = 128
MAP_SIZE = MAP_WIDTH ** 2
EXTENDED_APPEARANCE = 16128


def _row_capacity(size):
    return ((size + MAP_WIDTH - 1) // MAP_WIDTH) * MAP_WIDTH


@dataclass(frozen=True)
class NativeMapLayout:
    appearance_offset: int
    shader_appearance_offset: int
    glow_offset: int

    @classmethod
    def for_bones(cls, count, band_bytes=MAP_SIZE):
        if not 1 <= count <= 16384:
            raise ValueError('Native map layout requires 1..16384 bones')
        if band_bytes <= 0 or band_bytes > MAP_SIZE or band_bytes % MAP_WIDTH:
            raise ValueError('Invalid native band size')
        if band_bytes == MAP_SIZE:
            # Up to 18 bones use inline flags. The legacy extended layout reserves
            # two rows for its 19 packed digits (including the 65/66-bone cases).
            flags = max(19, (count * 2 + 6) // 7)
            extended = EXTENDED_APPEARANCE if flags == 19 else MAP_SIZE - _row_capacity(flags)
            appearance = MAP_SIZE if count <= 18 else extended
        else:
            flags = (count * 2 + 6) // 7
            extended = band_bytes - _row_capacity(flags)
            appearance = band_bytes if count <= 18 else extended
        return cls(appearance, extended, appearance - _row_capacity(count * 4))
