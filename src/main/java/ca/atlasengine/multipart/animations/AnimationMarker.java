package ca.atlasengine.multipart.animations;

import org.jetbrains.annotations.Nullable;

/**
 * A Blockbench timeline marker preserved from an animation's {@code markers} array
 * (useful for gameplay hit-windows, combo cancel windows, sound/camera cues, etc.).
 *
 * @param name  marker name (may be empty if unnamed)
 * @param time  marker timestamp in seconds
 * @param color optional Blockbench color identifier (palette index or hex string), or {@code null}
 */
public record AnimationMarker(String name, double time, @Nullable String color) {
    /** Marker timestamp rounded to the nearest 20 Hz server tick. */
    public int tick() {
        return (int) Math.round(time * 20.0);
    }
}
