package ca.atlasengine.multipart.animations;

import net.minestom.server.coordinate.Point;
import ca.atlasengine.multipart.ModelLoader;

public interface BoneAnimation {
    default boolean requiresExactExpression(){return false;}

    String name();

    String boneName();

    ModelLoader.AnimationType getType();

    Point getTransformAtTime(int time);

    boolean isPlaying();

    Point getTransform();
    default ca.atlasengine.multipart.mql.ShaderExpression[] shaderExpressions(){return null;}
    /** {@link #shaderExpressions()} as they will be {@code ticksAhead} ticks from now, or null when unknown. */
    default ca.atlasengine.multipart.mql.ShaderExpression[] shaderExpressions(double ticksAhead){return ticksAhead==0?shaderExpressions():null;}

    /** Read-only prediction with the current playback direction; does not run effects or callbacks. */
    default Point sampleTransform(double ticksAhead) {
        if (!Double.isFinite(ticksAhead) || ticksAhead < 0)
            throw new IllegalArgumentException("Prediction must use a finite nonnegative tick offset");
        if (ticksAhead == 0) return getTransform();
        throw new UnsupportedOperationException("Animation does not support read-only prediction");
    }

    /** Immutable identity of future motion for reuse; null opts custom channels out. */
    default Object predictionCacheKey(double ticksAhead) { return null; }

    /**
     * An independent copy that stays at the current moment, so that another thread may sample it.
     * Null opts out: for a channel that reads anything which can change, see {@link #predictionCacheKey}.
     */
    default BoneAnimation frozen() { return null; }

    /** Offset from now of the next keyframe, endpoint hold, or loop reset after ticksAhead. */
    default double nextSampleBoundary(double ticksAhead) {
        throw new UnsupportedOperationException("Animation does not expose prediction boundaries");
    }

    void setDirection(AnimationHandler.AnimationDirection direction);

    void stop();

    void play();

    void tick();
    void resume(short tick);
    short getTick();

    /** Exact fractional tick position (equals {@link #getTick()} when speed is 1.0 and un-scrubbed). */
    default double getTickPosition() { return getTick(); }

    /** Playback speed multiplier ({@code >= 0}, default {@code 1.0}). */
    default double getSpeed() { return 1.0; }
    default void setSpeed(double speed) {}

    /** Scrub this channel to the given timeline position in seconds. */
    default void seek(double seconds) {}

    /** Whether this channel belongs to an explicit animation layer ({@link AnimationHandler#playLayer}). */
    default boolean isLayer() { return false; }

    /** Whether this layer channel composes additively on top of lower layers. */
    default boolean isAdditive() { return false; }

    /** Composition priority for layer channels (higher values apply on top of lower values). */
    default int layerPriority() { return 0; }

    /** Blend weight in [0,1] applied to this animation's contribution (set by the owning ModelAnimation). */
    default double weight() { return 1.0; }
    default void setWeight(double weight) {}

    /** Notify the owning model when a future blend ramp changes without changing today's weight. */
    default void invalidatePrediction() {}
}
