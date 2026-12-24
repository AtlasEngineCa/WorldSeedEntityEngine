package ca.atlasengine.multipart.animations;

import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.Set;

/**
 * Configuration for playing an animation on an independent layer in {@link AnimationHandler#playLayer}.
 *
 * @param weight          target layer blend weight (finite, {@code >= 0}, default {@code 1.0})
 * @param boneMask        optional subset of bone names affected by this layer ({@code null} = all animated bones in the clip)
 * @param additive        when {@code true}, adds this layer's delta on top of lower layers; when {@code false}, blends/overrides lower layers on active bones
 * @param loopMode        optional loop mode override ({@code null} = use the clip's own {@link LoopMode})
 * @param speed           playback speed multiplier (finite, {@code >= 0}, default {@code 1.0})
 * @param transitionTicks fade-in duration in server ticks ({@code >= 0}, default {@code 0})
 * @param priority        composition priority; higher values apply on top of lower values (default {@code 0})
 */
public record LayerOptions(
        double weight,
        @Nullable Set<String> boneMask,
        boolean additive,
        @Nullable LoopMode loopMode,
        double speed,
        int transitionTicks,
        int priority
) {
    private static final LayerOptions DEFAULTS = new LayerOptions(1.0, null, false, null, 1.0, 0, 0);

    public LayerOptions {
        if (!Double.isFinite(weight) || weight < 0.0) {
            throw new IllegalArgumentException("Layer weight must be finite and nonnegative: " + weight);
        }
        if (!Double.isFinite(speed) || speed < 0.0) {
            throw new IllegalArgumentException("Layer speed must be finite and nonnegative: " + speed);
        }
        if (transitionTicks < 0) {
            throw new IllegalArgumentException("Layer transitionTicks must be nonnegative: " + transitionTicks);
        }
        boneMask = boneMask == null ? null : Set.copyOf(boneMask);
    }

    public LayerOptions(double weight, @Nullable Set<String> boneMask, boolean additive,
                        @Nullable LoopMode loopMode, double speed, int transitionTicks) {
        this(weight, boneMask, additive, loopMode, speed, transitionTicks, 0);
    }

    public static LayerOptions defaults() {
        return DEFAULTS;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private double weight = 1.0;
        private @Nullable Set<String> boneMask = null;
        private boolean additive = false;
        private @Nullable LoopMode loopMode = null;
        private double speed = 1.0;
        private int transitionTicks = 0;
        private int priority = 0;

        public Builder weight(double weight) {
            this.weight = weight;
            return this;
        }

        public Builder boneMask(@Nullable Collection<String> bones) {
            this.boneMask = bones == null ? null : Set.copyOf(bones);
            return this;
        }

        public Builder boneMask(String... bones) {
            this.boneMask = bones == null ? null : Set.of(bones);
            return this;
        }

        public Builder additive(boolean additive) {
            this.additive = additive;
            return this;
        }

        public Builder loopMode(@Nullable LoopMode loopMode) {
            this.loopMode = loopMode;
            return this;
        }

        public Builder speed(double speed) {
            this.speed = speed;
            return this;
        }

        public Builder transitionTicks(int transitionTicks) {
            this.transitionTicks = transitionTicks;
            return this;
        }

        public Builder priority(int priority) {
            this.priority = priority;
            return this;
        }

        public LayerOptions build() {
            return new LayerOptions(weight, boneMask, additive, loopMode, speed, transitionTicks, priority);
        }
    }
}
