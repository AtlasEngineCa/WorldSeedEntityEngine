package ca.atlasengine.multipart.pack;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe, ephemeral {@link PlayerSettingsStore} backed by a {@link ConcurrentHashMap}.
 */
public final class InMemoryPlayerSettingsStore implements PlayerSettingsStore {
    private final ConcurrentHashMap<UUID, PlayerRenderSettings> store = new ConcurrentHashMap<>();

    @Override
    public Optional<PlayerRenderSettings> load(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId must not be null");
        return Optional.ofNullable(store.get(playerId));
    }

    @Override
    public void save(UUID playerId, PlayerRenderSettings settings) {
        Objects.requireNonNull(playerId, "playerId must not be null");
        Objects.requireNonNull(settings, "settings must not be null");
        store.put(playerId, settings);
    }

    @Override
    public void delete(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId must not be null");
        store.remove(playerId);
    }

    @Override
    public boolean contains(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId must not be null");
        return store.containsKey(playerId);
    }

    public void clear() {
        store.clear();
    }
}
