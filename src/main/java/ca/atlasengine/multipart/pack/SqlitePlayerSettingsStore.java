package ca.atlasengine.multipart.pack;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Lightweight SQLite-backed {@link PlayerSettingsStore}.
 *
 * <p>Requires a SQLite JDBC driver on the runtime classpath (for example
 * {@code org.xerial:sqlite-jdbc}). All operations are thread-safe and use WAL journal mode
 * for file-backed databases.
 *
 * <p>Renderers ask for a player's settings several times per model per tick, so a loaded row is
 * remembered for a second, and then read again on another thread while the old one is still used.
 * Changes made through this store show at once; those made by another store on the same file, after
 * about that second. Only a row nobody has asked for in the last ten seconds is read while the caller
 * waits. Writing happens on a thread of its own, because a busy disk can take seconds and this is
 * called from the server's tick; {@link #close()} waits for it.
 *
 * <pre>{@code
 * var store = new SqlitePlayerSettingsStore(Path.of("data/wsee-settings.db"));
 * ModelEngine.setSettingsStore(lobby, store);
 * }</pre>
 */
public final class SqlitePlayerSettingsStore implements PlayerSettingsStore {
    private static final System.Logger LOGGER = System.getLogger(SqlitePlayerSettingsStore.class.getName());
    private static final Gson GSON = new Gson();
    private static final Type STRING_MAP_TYPE = new TypeToken<Map<String, String>>() {}.getType();

    /** Reading has a connection of its own, so that it never waits for a write. In memory there is only one. */
    private final Connection connection, reading;
    private final Object lock = new Object();
    final Object readLock;
    private volatile boolean closed;
    /** Null if writing is immediate. Its thread ends when there is nothing to do, so it keeps no server from exiting. */
    private final @Nullable ThreadPoolExecutor writer;
    /** Reads rows again that are still in use. Null if reading is immediate. */
    private final @Nullable ThreadPoolExecutor reader;
    /** Changes that are not in the file yet. */
    private final Map<UUID, Optional<PlayerRenderSettings>> unsaved = new ConcurrentHashMap<>();

    private record Remembered(Optional<PlayerRenderSettings> settings, long at) {
        boolean fresh() { return System.nanoTime() - at < REMEMBER_NANOS; }
        boolean usable() { return System.nanoTime() - at < USE_NANOS; }
    }
    private static final long REMEMBER_NANOS = 1_000_000_000L, USE_NANOS = 10 * REMEMBER_NANOS;
    private final Map<UUID, Remembered> remembered = new ConcurrentHashMap<>();
    /** Those whose row is being read again. */
    private final Set<UUID> refreshing = ConcurrentHashMap.newKeySet();

    /**
     * Opens (or creates) a SQLite database at {@code databaseFile}. Parent directories are created automatically.
     */
    public SqlitePlayerSettingsStore(Path databaseFile) throws IOException {
        Objects.requireNonNull(databaseFile, "databaseFile must not be null");
        Path abs = databaseFile.toAbsolutePath();
        if (abs.getParent() != null) {
            Files.createDirectories(abs.getParent());
        }
        this.connection = openConnection("jdbc:sqlite:" + abs, true);
        this.reading = openConnection("jdbc:sqlite:" + abs, true);
        this.readLock = new Object();
        this.writer = new ThreadPoolExecutor(0, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), run -> new Thread(run, "wsee-settings"));
        this.reader = new ThreadPoolExecutor(0, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), run -> new Thread(run, "wsee-settings-read"), new ThreadPoolExecutor.DiscardPolicy());
    }

    private SqlitePlayerSettingsStore() throws IOException {
        this.connection = this.reading = openConnection("jdbc:sqlite::memory:", false);
        this.readLock = lock;
        this.writer = this.reader = null;
    }

    /** Creates an ephemeral in-memory SQLite store (useful for unit tests). */
    public static SqlitePlayerSettingsStore inMemory() throws IOException {
        return new SqlitePlayerSettingsStore();
    }

    private static Connection openConnection(String jdbcUrl, boolean fileBacked) throws IOException {
        try {
            Class.forName("org.sqlite.JDBC");
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException(
                    "SQLite JDBC driver (org.xerial:sqlite-jdbc) is not on the runtime classpath", e);
        }
        try {
            Connection conn = DriverManager.getConnection(jdbcUrl);
            try (Statement st = conn.createStatement()) {
                st.execute("PRAGMA busy_timeout = 5000");
                if (fileBacked) {
                    st.execute("PRAGMA journal_mode = WAL");
                    st.execute("PRAGMA synchronous = NORMAL");
                }
                st.execute("""
                        CREATE TABLE IF NOT EXISTS wsee_player_settings (
                            player_uuid TEXT PRIMARY KEY,
                            pack_profile TEXT,
                            gpu_enabled INTEGER NOT NULL DEFAULT 1,
                            custom_json TEXT NOT NULL DEFAULT '{}',
                            updated_at INTEGER NOT NULL
                        )
                        """);
            }
            return conn;
        } catch (SQLException e) {
            throw new IOException("Failed to initialize SQLite player settings store at " + jdbcUrl, e);
        }
    }

    @Override
    public Optional<PlayerRenderSettings> load(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId must not be null");
        Optional<PlayerRenderSettings> changed = unsaved.get(playerId);
        if (changed != null) return changed;
        Remembered known = remembered.get(playerId);
        // Models tick for a moment longer while a server stops, and still ask.
        if (closed) return known == null ? Optional.empty() : known.settings();
        if (known != null && known.fresh()) return known.settings();
        if (known == null || reader == null || !known.usable()) return readAgain(playerId);
        if (refreshing.add(playerId)) reader.execute(() -> {
            try {
                if (!closed) readAgain(playerId);
            } catch (RuntimeException e) {
                LOGGER.log(System.Logger.Level.ERROR, ca.atlasengine.multipart.ConfigProblem.red("Player settings could not be read again"), e);
            } finally {
                refreshing.remove(playerId);
            }
        });
        return known.settings();
    }

    private Optional<PlayerRenderSettings> readAgain(UUID playerId) {
        synchronized (readLock) {
            Optional<PlayerRenderSettings> row = read(playerId);
            Optional<PlayerRenderSettings> changed = unsaved.get(playerId); // changed while this was reading
            return changed != null ? changed : remember(playerId, row);
        }
    }

    private void change(UUID playerId, Optional<PlayerRenderSettings> settings) {
        ensureOpen();
        if (writer == null) {
            synchronized (lock) {
                write(playerId, settings);
                remember(playerId, settings);
            }
            return;
        }
        unsaved.put(playerId, settings);
        writer.execute(() -> {
            if (unsaved.get(playerId) != settings) return; // changed again, and that one is behind this in the queue
            try {
                synchronized (lock) {
                    write(playerId, settings);
                }
            } catch (RuntimeException e) {
                LOGGER.log(System.Logger.Level.ERROR, ca.atlasengine.multipart.ConfigProblem.red("Player settings were not saved"), e);
            }
            synchronized (readLock) {
                remember(playerId, settings);
                unsaved.remove(playerId, settings);
            }
        });
    }

    /** Call with the read lock held, so an older row never replaces a newer one. */
    private Optional<PlayerRenderSettings> remember(UUID playerId, Optional<PlayerRenderSettings> settings) {
        if (remembered.size() >= 1024) remembered.values().removeIf(entry -> !entry.usable());
        remembered.put(playerId, new Remembered(settings, System.nanoTime()));
        return settings;
    }

    private Optional<PlayerRenderSettings> read(UUID playerId) {
        synchronized (readLock) {
            try (PreparedStatement ps = reading.prepareStatement(
                    "SELECT pack_profile, gpu_enabled, custom_json FROM wsee_player_settings WHERE player_uuid = ?")) {
                ps.setString(1, playerId.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return Optional.empty();
                    String profileStr = rs.getString(1);
                    ShaderPackProfile profile = ShaderPackProfile.parse(profileStr).orElse(null);
                    boolean gpuEnabled = rs.getInt(2) != 0;
                    String customJson = rs.getString(3);
                    Map<String, String> custom = (customJson == null || customJson.isBlank())
                            ? Map.of()
                            : GSON.fromJson(customJson, STRING_MAP_TYPE);
                    return Optional.of(new PlayerRenderSettings(profile, gpuEnabled, custom != null ? custom : Map.of()));
                }
            } catch (SQLException e) {
                throw new RuntimeException("Failed to load WSEE settings for " + playerId, e);
            }
        }
    }

    @Override
    public void save(UUID playerId, PlayerRenderSettings settings) {
        Objects.requireNonNull(playerId, "playerId must not be null");
        change(playerId, Optional.of(Objects.requireNonNull(settings, "settings must not be null")));
    }

    @Override
    public void delete(UUID playerId) {
        change(Objects.requireNonNull(playerId, "playerId must not be null"), Optional.empty());
    }

    private void write(UUID playerId, Optional<PlayerRenderSettings> changed) {
        try (PreparedStatement ps = connection.prepareStatement(changed.isEmpty()
                ? "DELETE FROM wsee_player_settings WHERE player_uuid = ?" : """
                INSERT INTO wsee_player_settings (player_uuid, pack_profile, gpu_enabled, custom_json, updated_at)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT(player_uuid) DO UPDATE SET
                    pack_profile = excluded.pack_profile,
                    gpu_enabled = excluded.gpu_enabled,
                    custom_json = excluded.custom_json,
                    updated_at = excluded.updated_at
                """)) {
            ps.setString(1, playerId.toString());
            if (changed.isPresent()) {
                PlayerRenderSettings settings = changed.get();
                ps.setString(2, settings.packProfile() == null ? null : settings.packProfile().id());
                ps.setInt(3, settings.gpuEnabled() ? 1 : 0);
                ps.setString(4, GSON.toJson(settings.custom()));
                ps.setLong(5, Instant.now().toEpochMilli());
            }
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to save WSEE settings for " + playerId, e);
        }
    }

    private void ensureOpen() {
        if (closed) throw new IllegalStateException("SqlitePlayerSettingsStore is closed");
    }

    @Override
    public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
        }
        if (reader != null) reader.shutdown();
        if (writer != null) {
            writer.shutdown();
            try {
                if (!writer.awaitTermination(30, TimeUnit.SECONDS)) LOGGER.log(System.Logger.Level.ERROR, "Gave up saving player settings after 30 seconds");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (readLock) {
            synchronized (lock) {
                try {
                    reading.close();
                    connection.close();
                } catch (SQLException ignored) {
                }
            }
        }
    }
}
