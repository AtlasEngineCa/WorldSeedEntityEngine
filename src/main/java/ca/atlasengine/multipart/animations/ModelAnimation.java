package ca.atlasengine.multipart.animations;

import java.util.List;
import java.util.OptionalDouble;
import java.util.Set;

public interface ModelAnimation {
    int priority();

    /** True only when active channels exactly match this whole clip minus the excluded bones. */
    default boolean hasBoneMask(Set<String> excludedBones) { return false; }

    int animationTime();

    String name();

    AnimationHandler.AnimationDirection direction();
    Set<String> getAnimatedBones();

    void setDirection(AnimationHandler.AnimationDirection direction);

    void stop();

    void stop(Set<String> animatedBones);

    void play(boolean resume);

    void tick();

    /** Current playback position in ticks while playing, or -1 if not playing. Used to time animation effects. */
    default int currentTick() {
        return -1;
    }
    /** Playback state is independent of phase: unbounded procedural clocks may be negative. */
    default boolean isPlaying() { return currentTick()>=0; }

    /** Whether this animation loops (Blockbench loop mode). Non-looping animations hold their last frame. */
    default boolean loops() {
        return true;
    }

    /** Blockbench / Bedrock loop mode ({@link LoopMode#ONCE}, {@link LoopMode#LOOP}, or {@link LoopMode#HOLD}). */
    default LoopMode loopMode() {
        return loops() ? LoopMode.LOOP : LoopMode.ONCE;
    }

    /** Playback speed multiplier ({@code >= 0}, default {@code 1.0}). */
    default double getSpeed() {
        return 1.0;
    }

    /** Set playback speed multiplier ({@code >= 0}, where {@code 1.0} is normal speed and {@code 0.0} pauses progression). */
    default void setSpeed(double speed) {
    }

    /** Scrub the animation timeline to {@code seconds} (clamped to clip length for finite clips). */
    default void seek(double seconds) {
    }

    /** Current playback position in seconds (or {@code 0.0} when stopped). */
    default double currentTimeSeconds() {
        int tick = currentTick();
        return tick < 0 ? 0.0 : tick / 20.0;
    }

    /** Whether this clip was authored with Blockbench/Bedrock {@code "override": true}. */
    default boolean isOverride() {
        return false;
    }

    /** Authored clip-level {@code blend_weight} multiplier (default {@code 1.0}). */
    default double blendWeight() {
        return 1.0;
    }

    /** Authored {@code start_delay} in seconds (default {@code 0.0}). */
    default double startDelaySeconds() {
        return 0.0;
    }

    /** Authored {@code loop_delay} in seconds (default {@code 0.0}). */
    default double loopDelaySeconds() {
        return 0.0;
    }

    /** Optional authored {@code anim_time_update} Molang expression, or {@code null} if unset. */
    default @org.jetbrains.annotations.Nullable String animTimeUpdate() {
        return null;
    }

    /** Timeline markers preserved from Blockbench (sorted by time). */
    default List<AnimationMarker> getMarkers() {
        return List.of();
    }

    /** Look up the first timeline marker with the given name and return its time in seconds. */
    default OptionalDouble getMarkerTime(String name) {
        if (name == null) return OptionalDouble.empty();
        for (AnimationMarker marker : getMarkers()) {
            if (name.equals(marker.name())) {
                return OptionalDouble.of(marker.time());
            }
        }
        return OptionalDouble.empty();
    }

    /** Current blend weight in [0,1]. */
    default double weight() {
        return 1.0;
    }

    /** Signed weight change per server tick; zero for custom animations without a known ramp. */
    default double blendRate() { return 0; }

    /** Weight prediction for render sampling; custom ramps must explicitly support it. */
    default double sampleWeight(double ticksAhead) {
        if (!Double.isFinite(ticksAhead) || ticksAhead < 0)
            throw new IllegalArgumentException("Prediction must use a finite nonnegative tick offset");
        if (ticksAhead == 0 || blendRate() == 0) return weight();
        throw new UnsupportedOperationException("Animation does not support blend prediction");
    }

    /** Next known blend-ramp endpoint strictly after the requested prediction offset. */
    default double nextWeightBoundary(double ticksAhead) {
        if (!Double.isFinite(ticksAhead) || ticksAhead < 0)
            throw new IllegalArgumentException("Invalid prediction offset");
        if (blendRate() == 0) return Double.POSITIVE_INFINITY;
        throw new UnsupportedOperationException("Custom blend ramp needs an explicit boundary predictor");
    }

    /** Set the blend weight immediately. */
    default void setWeight(double weight) {
    }

    /** Ramp the blend weight toward {@code target} over {@code ticks} ticks (0 = instant). */
    default void blendTo(double target, int ticks) {
    }

    /** True once this animation has finished blending out (weight and target both ~0) — safe to stop. */
    default boolean fadedOut() {
        return false;
    }

}
