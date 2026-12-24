package ca.atlasengine.multipart.animations;

import org.jetbrains.annotations.Nullable;

/**
 * A sound / particle / timeline effect authored on a Blockbench animation's "effects" track, resolved to a
 * playback tick. Fired by the {@link AnimationHandler} while the owning animation plays (see
 * {@link AnimationEffectHandler}).
 *
 * @param animation   the animation this effect belongs to
 * @param type        SOUND, PARTICLE or TIMELINE
 * @param tick        when it fires, in ticks from the start of the animation (Blockbench time * 20)
 * @param effect      the effect id — a sound key (SOUND) or particle id (PARTICLE); null for TIMELINE
 * @param locator     the locator/VFX/bone name the effect is anchored to, or null for the model origin
 * @param script      the Molang/script instruction (TIMELINE, and optional particle pre-effect script), or null
 * @param file        optional source filename from Blockbench (e.g. {@code "roar.ogg"} or {@code "fire.particle.json"})
 * @param volume      sound volume (default {@code 1.0f})
 * @param pitch       sound pitch (default {@code 1.0f})
 * @param soundSource optional Adventure sound category name (e.g. {@code "hostile"}, {@code "neutral"}, {@code "player"})
 */
public record AnimationEffect(
        String animation,
        Type type,
        int tick,
        @Nullable String effect,
        @Nullable String locator,
        @Nullable String script,
        @Nullable String file,
        float volume,
        float pitch,
        @Nullable String soundSource
) {
    /** Backwards-compatible constructor with default file/volume/pitch/soundSource. */
    public AnimationEffect(String animation, Type type, int tick,
                           @Nullable String effect, @Nullable String locator, @Nullable String script) {
        this(animation, type, tick, effect, locator, script, null, 1.0f, 1.0f, null);
    }

    public enum Type { SOUND, PARTICLE, TIMELINE }
}
