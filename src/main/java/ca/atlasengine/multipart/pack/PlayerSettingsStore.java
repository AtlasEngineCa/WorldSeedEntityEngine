package ca.atlasengine.multipart.pack;

import java.util.Optional;
import java.util.UUID;

/**
 * Persistence interface for per-player {@link PlayerRenderSettings}.
 *
 * <p>Servers can plug in any backing database (SQLite, PostgreSQL, Redis, MongoDB, etc.) and
 * register it globally via {@link ca.atlasengine.multipart.ModelEngine#setSettingsStore(PlayerSettingsStore)}
 * or per-world via
 * {@link ca.atlasengine.multipart.ModelEngine#setSettingsStore(net.minestom.server.instance.Instance, PlayerSettingsStore)}.
 *
 * <p>Built-in implementations:
 * <ul>
 *   <li>{@link SqlitePlayerSettingsStore} — lightweight embedded SQLite database.</li>
 *   <li>{@link InMemoryPlayerSettingsStore} — ephemeral in-memory map (default).</li>
 * </ul>
 */
public interface PlayerSettingsStore extends AutoCloseable {

    /**
     * Loads the persisted settings for {@code playerId}, or {@link Optional#empty()} if none are stored.
     */
    Optional<PlayerRenderSettings> load(UUID playerId);

    /**
     * Persists (inserts or updates) the settings for {@code playerId}.
     */
    void save(UUID playerId, PlayerRenderSettings settings);

    /**
     * Removes any stored settings for {@code playerId}.
     */
    void delete(UUID playerId);

    /**
     * Returns {@code true} if settings exist for {@code playerId}.
     */
    default boolean contains(UUID playerId) {
        return load(playerId).isPresent();
    }

    @Override
    default void close() {}
}
