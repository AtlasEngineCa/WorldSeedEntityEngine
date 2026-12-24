package ca.atlasengine.multipart.animations;

import com.google.gson.JsonElement;
import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.Set;

public interface AnimationHandler extends AutoCloseable {
    /**
     * Register a stopped clip. Replacing a name cancels its old playback and completion callback,
     * releases standard bone channels, and resumes any loop interrupted by that one-shot.
     * Parsing/compilation failures leave the existing registration and playback intact.
     * Call on the model's tick thread, as with other playback mutations.
     */
    void registerAnimation(String name, JsonElement animation, int priority);

    /** Replace by name with the same cancellation semantics; custom animators own their bindings. */
    void registerAnimation(ModelAnimation animator);

    /**
     * Play an animation on repeat
     *
     * @param animation name of animation to play
     */
    void playRepeat(String animation) throws IllegalArgumentException;

    void playRepeat(String animation, AnimationDirection direction) throws IllegalArgumentException;

    /**
     * Crossfade to a repeating animation over {@code blendTicks} ticks: it blends in while whatever is
     * currently playing blends out (weighted blend). {@code blendTicks <= 0} is a hard swap.
     *
     * @param animation name of the animation to blend to
     * @param blendTicks blend duration in ticks
     */
    void playRepeat(String animation, int blendTicks) throws IllegalArgumentException;

    void playRepeat(String animation, AnimationDirection direction, int blendTicks) throws IllegalArgumentException;

    /**
     * Stop a repeating animation
     *
     * @param animation name of animation to stop
     */
    void stopRepeat(String animation) throws IllegalArgumentException;


    /**
     * Play an animation once
     *
     * @param animation name of animation to play
     * @param override If true (default), fully overrides repeating background animations. If false, overrides only bones used in new animation.
     * @param cb       callback to call when animation is finished
     */
    void playOnce(String animation, boolean override, Runnable cb) throws IllegalArgumentException;

    /**
     * Play an animation once with no completion callback.
     *
     * @param animation name of animation to play
     */
    default void playOnce(String animation) throws IllegalArgumentException {
        playOnce(animation, null);
    }

    /**
     * Play an animation once
     *
     * @param animation name of animation to play
     * @param cb        callback to call when animation is finished (may be null)
     */
    void playOnce(String animation, @Nullable Runnable cb) throws IllegalArgumentException;

    /**
     * Crossfade from the current repeat into a one-shot, then crossfade back over the final
     * {@code blendTicks}. This is the only supported overlap: weights are complementary and no
     * unrelated full-strength animations can run concurrently.
     * <p>
     * {@code playRepeat} may be called while the one-shot plays: it does not disturb the
     * one-shot, and the new clip is the one it blends back into.
     */
    void playOnce(String animation, int blendTicks, Runnable cb) throws IllegalArgumentException;

    void playOnce(String animation, AnimationDirection direction, boolean override, Runnable cb) throws IllegalArgumentException;

    /**
     * End the current one-shot early. It fades out over {@code blendTicks} while the active
     * repeating animation fades back in, exactly as at the end of
     * {@link #playOnce(String, int, Runnable)}; {@code 0} cuts to the repeating animation on the
     * next tick. The completion callback and {@code AnimationCompleteEvent} fire when the fade
     * is over. A one-shot that is already fading out keeps its fade, and one played with
     * {@code override = false} is always cut.
     *
     * @return {@code true} if a one-shot was playing, so the caller knows its callback will
     *         report a cancelled clip rather than a finished one
     */
    default boolean stopOnce(int blendTicks) { return false; }

    /**
     * Stop all currently playing repeating, one-shot, and layered animations and redraw the model's rest pose.
     */
    default void stopAll() {}

    /**
     * Play an animation on a named concurrent layer using default {@link LayerOptions}.
     *
     * @param layerId   logical layer identifier (replaces any existing clip on this layer)
     * @param animation registered animation name
     */
    default void playLayer(String layerId, String animation) throws IllegalArgumentException {
        playLayer(layerId, animation, LayerOptions.defaults());
    }

    /**
     * Play an animation on a named concurrent layer (supporting bone masks, additive blending,
     * independent weights, speed multipliers, loop modes, and transition crossfades) without
     * disturbing {@link #playRepeat} or {@link #playOnce}.
     *
     * @param layerId   logical layer identifier (replaces any existing clip on this layer)
     * @param animation registered animation name
     * @param options   layer playback and composition options
     */
    default void playLayer(String layerId, String animation, LayerOptions options) throws IllegalArgumentException {
        throw new UnsupportedOperationException("This AnimationHandler does not support animation layers");
    }

    /**
     * Stop the named animation layer immediately.
     *
     * @param layerId logical layer identifier
     */
    default void stopLayer(String layerId) {
        stopLayer(layerId, 0);
    }

    /**
     * Stop the named animation layer, optionally fading its weight out over {@code transitionTicks} ticks.
     *
     * @param layerId         logical layer identifier
     * @param transitionTicks fade-out duration in ticks ({@code 0} = immediate)
     */
    default void stopLayer(String layerId, int transitionTicks) {}

    /**
     * Adjust the blend weight of an active layer, optionally ramping over {@code transitionTicks} ticks.
     *
     * @param layerId         logical layer identifier
     * @param weight          target layer weight ({@code >= 0})
     * @param transitionTicks ramp duration in ticks ({@code 0} = immediate)
     */
    default void setLayerWeight(String layerId, double weight, int transitionTicks) {}

    /** Return whether a layer with the given identifier is currently active. */
    default boolean isLayerPlaying(String layerId) { return false; }

    /** Return an unmodifiable set of currently active layer identifiers. */
    default Set<String> getActiveLayers() { return Set.of(); }

    /**
     * Destroy the animation handler and cancel its scheduled tick task.
     */
    void destroy();

    @Override
    default void close() {
        destroy();
    }

    /**
     * Return whether the named animation is currently playing (either as a one-shot or repeating).
     *
     * @param animation animation name
     * @return true if currently active
     */
    default boolean isPlaying(String animation) {
        if (animation == null) return false;
        ModelAnimation anim = getAnimation(animation);
        return anim != null && anim.isPlaying() && !anim.fadedOut();
    }

    /**
     * Return an unmodifiable view of all registered animation names.
     *
     * @return registered animation names
     */
    default Set<String> getAnimationNames() {
        return Set.copyOf(animationPriorities().keySet());
    }

    /**
     * Get the current animation
     *
     * @return current animation
     */
    @Nullable String getPlaying();


    /**
     * Get the current repeating animation
     *
     * @return current repeating animation
     */
    @Nullable String getRepeating();

    /**
     * Get an animation by key
     *
     * @return animation object
     */
    @Nullable ModelAnimation getAnimation(String animation);

    Map<String, Integer> animationPriorities();

    /** The built-in effect handler: plays the sound / particle whose id is a valid Minecraft key at the
     *  effect's locator (or model origin) for the model's viewers. Timeline effects are ignored. */
    AnimationEffectHandler DEFAULT_EFFECT_HANDLER = AnimationHandlerImpl::playDefaultEffect;

    /**
     * Set how Blockbench animation effects (sound / particle / timeline) are handled when they fire.
     * Replace the {@link #DEFAULT_EFFECT_HANDLER} to map effect ids to your own sounds/particles/logic.
     *
     * @param handler the handler, or null to ignore all effects
     */
    void setEffectHandler(AnimationEffectHandler handler);

    enum AnimationDirection {
        FORWARD,
        BACKWARD,
        PAUSE
    }
}
