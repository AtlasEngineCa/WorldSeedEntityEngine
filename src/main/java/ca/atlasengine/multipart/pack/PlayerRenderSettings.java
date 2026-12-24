package ca.atlasengine.multipart.pack;

import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Per-player WSEE render and resource-pack settings.
 *
 * <p>Loaded from (and saved to) a {@link PlayerSettingsStore}, and consulted by
 * {@link ResourcePackBundle#resolve(PlayerRenderSettings)} to decide which resource pack to send.
 *
 * @param packProfile chosen shader pack profile, or {@code null} if the player has not chosen yet
 * @param gpuEnabled  {@code false} sends the player the bundle's CPU pack (if present) and renders
 *                    models via per-viewer CPU display entities for this player even while other
 *                    players watch GPU-accelerated carriers (defaults to {@code true})
 * @param custom      optional extensible string settings owned by the host server
 */
public record PlayerRenderSettings(
        @Nullable ShaderPackProfile packProfile,
        boolean gpuEnabled,
        Map<String, String> custom
) {
    private static final PlayerRenderSettings UNSET = new PlayerRenderSettings(null, true, Map.of());
    private static final PlayerRenderSettings DEFAULTS = new PlayerRenderSettings(ShaderPackProfile.DEFAULT, true, Map.of());

    public PlayerRenderSettings {
        custom = custom == null || custom.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(custom));
    }

    /** Initial state for a first-time player who has not picked a shader pack profile yet. */
    public static PlayerRenderSettings unset() {
        return UNSET;
    }

    /** Default settings with {@link ShaderPackProfile#DEFAULT} and GPU rendering enabled. */
    public static PlayerRenderSettings defaults() {
        return DEFAULTS;
    }

    /** Convenience factory with a chosen {@link ShaderPackProfile} and GPU rendering enabled. */
    public static PlayerRenderSettings of(ShaderPackProfile profile) {
        Objects.requireNonNull(profile, "ShaderPackProfile must not be null");
        return new PlayerRenderSettings(profile, true, Map.of());
    }

    /** Returns {@code true} if the player has explicitly chosen (or been assigned) a pack profile. */
    public boolean hasChosenPack() {
        return packProfile != null;
    }

    /** Returns the chosen profile, falling back to {@link ShaderPackProfile#DEFAULT} if unset. */
    public ShaderPackProfile effectiveProfile() {
        return packProfile != null ? packProfile : ShaderPackProfile.DEFAULT;
    }

    /** Returns a copy with {@code packProfile} updated (pass {@code null} to clear the choice). */
    public PlayerRenderSettings withPackProfile(@Nullable ShaderPackProfile profile) {
        return new PlayerRenderSettings(profile, gpuEnabled, custom);
    }

    /** Returns a copy with {@code gpuEnabled} updated. */
    public PlayerRenderSettings withGpuEnabled(boolean enabled) {
        return new PlayerRenderSettings(packProfile, enabled, custom);
    }

    /** Returns a copy with an extra key/value setting added or updated (or removed if {@code value == null}). */
    public PlayerRenderSettings withCustom(String key, @Nullable String value) {
        Objects.requireNonNull(key, "Custom setting key must not be null");
        Map<String, String> copy = new LinkedHashMap<>(custom);
        if (value == null) copy.remove(key);
        else copy.put(key, value);
        return new PlayerRenderSettings(packProfile, gpuEnabled, copy);
    }

    /** Reads an optional custom setting by key. */
    public Optional<String> custom(String key) {
        return Optional.ofNullable(custom.get(key));
    }
}
