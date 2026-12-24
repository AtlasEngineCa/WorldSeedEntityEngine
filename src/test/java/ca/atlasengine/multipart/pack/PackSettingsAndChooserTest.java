package ca.atlasengine.multipart.pack;

import net.minestom.server.MinecraftServer;
import net.minestom.server.dialog.Dialog;
import net.minestom.server.dialog.DialogAction;
import net.minestom.server.instance.InstanceContainer;
import net.minestom.server.world.DimensionType;
import ca.atlasengine.multipart.ModelEngine;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

class PackSettingsAndChooserTest {

    @BeforeAll
    static void initServer() {
        MinecraftServer.init();
    }

    @AfterEach
    void resetEngineStores() {
        ModelEngine.setSettingsStore(new InMemoryPlayerSettingsStore());
        ModelEngine.clearAllPlayerSettingsOverrides();
        ModelEngine.setSettingsOverrideResolver(null);
    }

    @Test
    void aClosedStoreStillAnswers(@TempDir Path folder) throws Exception {
        var player = java.util.UUID.randomUUID();
        var store = new SqlitePlayerSettingsStore(folder.resolve("closed.db"));
        store.save(player, PlayerRenderSettings.unset().withGpuEnabled(false));
        store.close();
        assertFalse(store.load(player).orElseThrow().gpuEnabled());
        assertTrue(store.load(java.util.UUID.randomUUID()).isEmpty());
    }

    @Test
    void sqliteStorePersistsAcrossReopen(@TempDir Path dir) throws Exception {
        Path dbFile = dir.resolve("nested/settings.db");
        UUID p1 = UUID.randomUUID();
        UUID p2 = UUID.randomUUID();

        try (var store = new SqlitePlayerSettingsStore(dbFile)) {
            assertTrue(store.load(p1).isEmpty());

            PlayerRenderSettings apple = PlayerRenderSettings.of(ShaderPackProfile.APPLE)
                    .withGpuEnabled(true)
                    .withCustom("lod", "high");
            store.save(p1, apple);
            store.save(p2, PlayerRenderSettings.unset().withGpuEnabled(false));

            assertEquals(Optional.of(apple), store.load(p1));
            assertFalse(store.load(p2).orElseThrow().hasChosenPack());
            assertFalse(store.load(p2).orElseThrow().gpuEnabled());
        }

        // Reopen from disk to prove persistence.
        try (var reopened = new SqlitePlayerSettingsStore(dbFile)) {
            PlayerRenderSettings loaded1 = reopened.load(p1).orElseThrow();
            assertEquals(ShaderPackProfile.APPLE, loaded1.packProfile());
            assertTrue(loaded1.hasChosenPack());
            assertTrue(loaded1.gpuEnabled());
            assertEquals(Optional.of("high"), loaded1.custom("lod"));

            // Update existing row.
            reopened.save(p1, loaded1.withPackProfile(ShaderPackProfile.DEFAULT));
            assertEquals(ShaderPackProfile.DEFAULT, reopened.load(p1).orElseThrow().packProfile());

            // Delete row.
            reopened.delete(p1);
            assertTrue(reopened.load(p1).isEmpty());
        }
    }

    @Test
    void sqliteStoreRemembersRowsButSeesItsOwnChangesAtOnce(@TempDir Path dir) throws Exception {
        UUID player = UUID.randomUUID();
        try (var store = new SqlitePlayerSettingsStore(dir.resolve("s.db")); var other = new SqlitePlayerSettingsStore(dir.resolve("s.db"))) {
            assertTrue(store.load(player).isEmpty());
            store.save(player, PlayerRenderSettings.unset().withGpuEnabled(false));
            assertFalse(store.load(player).orElseThrow().gpuEnabled());
            assertSame(store.load(player), store.load(player), "Repeated loads must not query the database");
            // Each store writes on a thread of its own: without waiting, the first change could be written over the second.
            for (int i = 0; i < 100 && other.load(player).isEmpty(); i++) Thread.sleep(100);
            assertFalse(other.load(player).orElseThrow().gpuEnabled());
            // Another store on the same file is seen within a second of being written, which a busy disk can delay.
            other.save(player, PlayerRenderSettings.unset().withGpuEnabled(true));
            for (int i = 0; i < 100 && !store.load(player).orElseThrow().gpuEnabled(); i++) Thread.sleep(100);
            assertTrue(store.load(player).orElseThrow().gpuEnabled());
            store.delete(player);
            assertTrue(store.load(player).isEmpty());
        }
    }

    /** A busy disk once held up a server's tick for three seconds while a player chose a pack. */
    @Test
    void aBusyDatabaseDoesNotHoldUpTheCaller(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("s.db");
        UUID player = UUID.randomUUID(), someoneElse = UUID.randomUUID();
        try (var store = new SqlitePlayerSettingsStore(file)) {
            try (var busy = java.sql.DriverManager.getConnection("jdbc:sqlite:" + file); var statement = busy.createStatement()) {
                statement.execute("BEGIN IMMEDIATE");
                long start = System.nanoTime();
                store.save(player, PlayerRenderSettings.unset().withGpuEnabled(false));
                assertFalse(store.load(player).orElseThrow().gpuEnabled());
                assertTrue(store.load(someoneElse).isEmpty());
                assertTrue(System.nanoTime() - start < 500_000_000L, "saving and loading must not wait for the disk");
                statement.execute("COMMIT");
            }
        }
        try (var reopened = new SqlitePlayerSettingsStore(file)) {
            assertFalse(reopened.load(player).orElseThrow().gpuEnabled(), "closing waits for what is not saved yet");
        }
    }

    /** Models ask for a row all the time, on the tick: reading it again must not hold that up. */
    @Test
    void aRowInUseIsReadAgainWithoutTheCallerWaiting(@TempDir Path dir) throws Exception {
        UUID player = UUID.randomUUID();
        try (var store = new SqlitePlayerSettingsStore(dir.resolve("s.db")); var other = new SqlitePlayerSettingsStore(dir.resolve("s.db"))) {
            assertTrue(store.load(player).isEmpty());
            other.save(player, PlayerRenderSettings.unset().withGpuEnabled(false));
            Thread.sleep(1500); // the row is no longer fresh
            synchronized (store.readLock) { // as if the disk did not answer
                var caller = java.util.concurrent.CompletableFuture.supplyAsync(() -> store.load(player));
                assertTrue(caller.get(5, java.util.concurrent.TimeUnit.SECONDS).isEmpty(), "the old row, at once");
            }
            for (int i = 0; i < 100 && store.load(player).isEmpty(); i++) Thread.sleep(50);
            assertFalse(store.load(player).orElseThrow().gpuEnabled(), "and then what the other store has written");
        }
    }

    @Test
    void perWorldCustomStoreAndOverridesWork(@TempDir Path dir) throws Exception {
        InstanceContainer worldA = MinecraftServer.getInstanceManager().createInstanceContainer(DimensionType.OVERWORLD);
        InstanceContainer worldB = MinecraftServer.getInstanceManager().createInstanceContainer(DimensionType.OVERWORLD);

        // Custom user-implemented PlayerSettingsStore passed to worldA
        Map<UUID, PlayerRenderSettings> customBacking = new ConcurrentHashMap<>();
        PlayerSettingsStore customStore = new PlayerSettingsStore() {
            @Override
            public Optional<PlayerRenderSettings> load(UUID playerId) {
                return Optional.ofNullable(customBacking.get(playerId));
            }

            @Override
            public void save(UUID playerId, PlayerRenderSettings settings) {
                customBacking.put(playerId, settings);
            }

            @Override
            public void delete(UUID playerId) {
                customBacking.remove(playerId);
            }
        };

        try (var sqliteStore = new SqlitePlayerSettingsStore(dir.resolve("global.db"))) {
            ModelEngine.setSettingsStore(sqliteStore);
            ModelEngine.setSettingsStore(worldA, customStore);

            UUID playerId = UUID.randomUUID();
            // Save APPLE in worldA's custom store, DEFAULT in global SQLite store (used by worldB)
            ModelEngine.setPlayerSettings(playerId, worldA, PlayerRenderSettings.of(ShaderPackProfile.APPLE));
            ModelEngine.setPlayerSettings(playerId, worldB, PlayerRenderSettings.of(ShaderPackProfile.DEFAULT));

            assertEquals(ShaderPackProfile.APPLE, ModelEngine.getPlayerSettings(playerId, worldA).packProfile());
            assertEquals(ShaderPackProfile.DEFAULT, ModelEngine.getPlayerSettings(playerId, worldB).packProfile());
            assertEquals(ShaderPackProfile.APPLE, customBacking.get(playerId).packProfile());

            // Runtime API override takes precedence over both without mutating stored values.
            ModelEngine.overridePlayerSettings(playerId, PlayerRenderSettings.of(ShaderPackProfile.APPLE).withGpuEnabled(false));
            PlayerRenderSettings overridden = ModelEngine.getPlayerSettings(playerId, worldB);
            assertEquals(ShaderPackProfile.APPLE, overridden.packProfile());
            assertFalse(overridden.gpuEnabled());

            // Clearing override restores the persisted value.
            ModelEngine.clearPlayerSettingsOverride(playerId);
            PlayerRenderSettings restored = ModelEngine.getPlayerSettings(playerId, worldB);
            assertEquals(ShaderPackProfile.DEFAULT, restored.packProfile());
            assertTrue(restored.gpuEnabled());
        }
    }

    @Test
    void resourcePackBundleResolvesPackFromSettings(@TempDir Path dir) throws Exception {
        Path defaultZip = dir.resolve("resource-pack.zip");
        Path appleZip = dir.resolve("resource-pack-apple.zip");
        Path cpuZip = dir.resolve("cpu-pack.zip");
        Files.writeString(defaultZip, "default-pack-bytes", StandardCharsets.UTF_8);
        Files.writeString(appleZip, "apple-pack-bytes", StandardCharsets.UTF_8);
        Files.writeString(cpuZip, "cpu-pack-bytes", StandardCharsets.UTF_8);

        ResourcePackBundle bundle = ResourcePackBundle.fromDirectory(dir, cpuZip);
        assertTrue(bundle.hasAppleVariant());
        assertNotEquals(bundle.defaultPack().sha1(), bundle.applePack().orElseThrow().sha1());

        // DEFAULT settings -> resource-pack.zip
        assertEquals(defaultZip.toAbsolutePath(), bundle.resolve(PlayerRenderSettings.of(ShaderPackProfile.DEFAULT)).file());
        // APPLE settings -> resource-pack-apple.zip
        assertEquals(appleZip.toAbsolutePath(), bundle.resolve(PlayerRenderSettings.of(ShaderPackProfile.APPLE)).file());
        // Unset settings -> safe DEFAULT fallback
        assertEquals(defaultZip.toAbsolutePath(), bundle.resolve(PlayerRenderSettings.unset()).file());
        // GPU disabled -> CPU fallback pack
        assertEquals(cpuZip.toAbsolutePath(),
                bundle.resolve(PlayerRenderSettings.of(ShaderPackProfile.APPLE).withGpuEnabled(false)).file());
    }

    @Test
    void packChooserDialogAndProfileParsing() {
        assertEquals(Optional.of(ShaderPackProfile.APPLE), ShaderPackProfile.parse("mac"));
        assertEquals(Optional.of(ShaderPackProfile.APPLE), ShaderPackProfile.parse("Apple"));
        assertEquals(Optional.of(ShaderPackProfile.APPLE), ShaderPackProfile.parse("m5"));
        assertEquals(Optional.of(ShaderPackProfile.DEFAULT), ShaderPackProfile.parse("nvidia"));
        assertEquals(Optional.of(ShaderPackProfile.DEFAULT), ShaderPackProfile.parse("AMD"));
        assertEquals(Optional.of(ShaderPackProfile.DEFAULT), ShaderPackProfile.parse("default"));
        assertTrue(ShaderPackProfile.parse("unknown").isEmpty());

        Dialog mandatory = PackChooser.createDialog(false);
        assertInstanceOf(Dialog.MultiAction.class, mandatory);
        Dialog.MultiAction ma = (Dialog.MultiAction) mandatory;
        assertFalse(ma.metadata().canCloseWithEscape());
        assertEquals(3, ma.actions().size());
        assertEquals(PackChooser.ACTION_LEGACY, ((DialogAction.Custom) ma.actions().get(2).action()).key());
        assertEquals(PackChooser.ACTION_DEFAULT, ((DialogAction.Custom) ma.actions().get(0).action()).key());
        assertEquals(PackChooser.ACTION_APPLE, ((DialogAction.Custom) ma.actions().get(1).action()).key());

        Dialog optional = PackChooser.createDialog(true);
        assertTrue(optional.metadata().canCloseWithEscape());
    }

    private static net.minestom.server.entity.Player player(java.util.List<Object> sent) {
        var connection = new net.minestom.server.network.player.PlayerConnection() {
            @Override public void sendPacket(net.minestom.server.network.packet.server.SendablePacket packet) { sent.add(packet); }
            @Override public java.net.SocketAddress getRemoteAddress() { return new java.net.InetSocketAddress("127.0.0.1", 25565); }
        };
        return new net.minestom.server.entity.Player(connection,
                new net.minestom.server.network.player.GameProfile(UUID.randomUUID(), "chooser"));
    }

    @Test
    void gateGivesBackTheGameModeAndFlightItTookAway() {
        InstanceContainer world = MinecraftServer.getInstanceManager().createInstanceContainer(DimensionType.OVERWORLD);
        var gate = PackChooser.blackScreenGate(new net.minestom.server.event.GlobalEventHandler(), world,
                net.minestom.server.coordinate.Pos.ZERO, (_, _, done) -> done.run(), _ -> {});
        var player = player(new java.util.ArrayList<>());
        player.setGameMode(net.minestom.server.entity.GameMode.SURVIVAL);
        double speed = player.getAttribute(net.minestom.server.entity.attribute.Attribute.MOVEMENT_SPEED).getBaseValue();

        gate.freezeInVoid(player);
        assertTrue(gate.isStaged(player.getUuid()));
        assertEquals(net.minestom.server.entity.GameMode.SPECTATOR, player.getGameMode());
        assertTrue(player.isFlying());

        gate.unfreeze(player);
        assertFalse(gate.isStaged(player.getUuid()));
        assertEquals(net.minestom.server.entity.GameMode.SURVIVAL, player.getGameMode());
        assertFalse(player.isAllowFlying());
        assertFalse(player.isFlying());
        assertFalse(player.isInvisible());
        assertEquals(speed, player.getAttribute(net.minestom.server.entity.attribute.Attribute.MOVEMENT_SPEED).getBaseValue());
    }

    @Test
    void aScreenOfTheServersOwnOnlyHandsBackTheSettings() {
        InstanceContainer world = MinecraftServer.getInstanceManager().createInstanceContainer(DimensionType.OVERWORLD);
        var events = new net.minestom.server.event.GlobalEventHandler();
        var sent = new java.util.ArrayList<PlayerRenderSettings>();
        var opened = new java.util.ArrayList<SettingsScreen.Reason>();
        var answer = new java.util.concurrent.atomic.AtomicReference<java.util.function.Consumer<PlayerRenderSettings>>();
        var gate = PackChooser.blackScreenGate(events, world, net.minestom.server.coordinate.Pos.ZERO, (_, settings, _) -> sent.add(settings), _ -> {})
                .withScreen((_, current, reason, chosen) -> {
                    assertEquals(opened.isEmpty(), !current.hasChosenPack());
                    opened.add(reason);
                    answer.set(chosen);
                });
        var player = player(new java.util.ArrayList<>());

        events.call(new net.minestom.server.event.player.PlayerSpawnEvent(player, gate.stagingInstance(), true));
        assertTrue(sent.isEmpty(), "nothing is sent before the player has chosen");
        answer.get().accept(PlayerRenderSettings.unset().withCustom("lod", "high"));
        MinecraftServer.getSchedulerManager().processTick();
        assertEquals(List.of(PlayerRenderSettings.defaults().withCustom("lod", "high")), sent);
        assertEquals(sent.getFirst(), ModelEngine.getPlayerSettings(player.getUuid(), world), "and it is saved");

        events.call(new net.minestom.server.event.player.PlayerResourcePackStatusEvent(player, UUID.randomUUID(), net.kyori.adventure.resource.ResourcePackStatus.FAILED_RELOAD));
        for (int i = 0; i < 21; i++) player.scheduler().processTick();
        assertEquals(List.of(SettingsScreen.Reason.JOIN, SettingsScreen.Reason.LOAD_FAILED), opened);
        answer.get().accept(sent.getFirst().withGpuEnabled(false));
        MinecraftServer.getSchedulerManager().processTick();
        assertFalse(sent.getLast().gpuEnabled());
    }

    @Test
    void aFailedPackOffersCpuModeAndTheSamePackAgain() {
        for (var profile : ShaderPackProfile.values()) {
            var dialog = assertInstanceOf(Dialog.MultiAction.class, PackChooser.createLoadFailedDialog(profile));
            var keys = dialog.actions().stream().map(button -> ((DialogAction.Custom) button.action()).key()).toList();
            assertEquals(List.of(PackChooser.ACTION_LEGACY,
                    profile == ShaderPackProfile.APPLE ? PackChooser.ACTION_APPLE : PackChooser.ACTION_DEFAULT), keys);
        }
    }

    @Test
    void legacyPlayersGetTheShaderFreePackFromTheBuildDirectory(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("resource-pack.zip"), "default");
        assertTrue(ResourcePackBundle.fromDirectory(dir).cpuPack().isEmpty());

        Files.writeString(dir.resolve(ResourcePackBundle.LEGACY_FILE_NAME), "legacy");
        ResourcePackBundle bundle = ResourcePackBundle.fromDirectory(dir);
        PlayerRenderSettings legacy = PlayerRenderSettings.defaults().withGpuEnabled(false);
        assertEquals(dir.resolve(ResourcePackBundle.LEGACY_FILE_NAME).toAbsolutePath(), bundle.resolve(legacy).file());
        assertEquals(dir.resolve("resource-pack.zip").toAbsolutePath(), bundle.resolve(PlayerRenderSettings.defaults()).file());
    }

    @Test
    void bundleSenderSendsTheResolvedPackAndNeedsUris(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("resource-pack.zip"), "default");
        Files.writeString(dir.resolve("resource-pack-apple.zip"), "apple");
        ResourcePackBundle bare = ResourcePackBundle.fromDirectory(dir);
        var sent = new java.util.ArrayList<Object>();
        var player = player(sent);

        assertThrows(IllegalStateException.class, () -> PackChooser.PackSender.of(bare)
                .send(player, PlayerRenderSettings.of(ShaderPackProfile.APPLE), () -> {}));

        ResourcePackBundle hosted = bare.withUris(pack -> java.net.URI.create("https://example.com/" + pack.file().getFileName()));
        PackChooser.PackSender.of(hosted).send(player, PlayerRenderSettings.of(ShaderPackProfile.APPLE), () -> {});
        var push = sent.stream()
                .filter(net.minestom.server.network.packet.server.common.ResourcePackPushPacket.class::isInstance)
                .map(net.minestom.server.network.packet.server.common.ResourcePackPushPacket.class::cast)
                .findFirst().orElseThrow();
        assertEquals("https://example.com/resource-pack-apple.zip", push.url());
        assertEquals(hosted.applePack().orElseThrow().sha1(), push.hash());
        assertTrue(push.forced());
    }
}
