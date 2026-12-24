package ca.atlasengine.multipart.animations;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.kyori.adventure.key.Key;
import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.Player;
import net.minestom.server.instance.InstanceContainer;
import net.minestom.server.network.ConnectionState;
import net.minestom.server.network.packet.server.SendablePacket;
import net.minestom.server.network.packet.server.ServerPacket;
import net.minestom.server.network.packet.server.play.SpawnEntityPacket;
import net.minestom.server.network.player.GameProfile;
import net.minestom.server.network.player.PlayerConnection;
import ca.atlasengine.multipart.GenericModelImpl;
import ca.atlasengine.multipart.ModelEngine;
import ca.atlasengine.multipart.ModelRenderDriver;
import ca.atlasengine.multipart.RenderMode;
import ca.atlasengine.multipart.pack.PlayerRenderSettings;
import net.worldseed.particleemitter.effect.ParticleEffect;
import net.worldseed.particleemitter.render.GpuParticleAtlas;
import net.worldseed.particleemitter.runtime.ParticleEffects;
import ca.atlasengine.resourcepack.PackBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end tests for Blockbench sound & particle animation effects, locator world-position
 * tracking in both CPU and GPU render modes, PackBuilder sound/particle bundling, and optional
 * {@code ParticleEmitter} auto-detection & graceful fallback.
 */
class ParticleAndSoundIntegrationTest {

    @AfterEach
    void cleanup() {
        ParticleEmitterSupport.setEnabledForTesting(true);
        ParticleEmitterSupport.reset();
    }

    private static String sampleBbmodel() {
        // Minimal valid 1x1 PNG in base64
        String pngBase64 = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==";
        String fakeOggBase64 = "data:audio/ogg;base64," + Base64.getEncoder().encodeToString("OggS-test".getBytes(StandardCharsets.UTF_8));
        return """
                {
                  "meta": {"format_version": "4.10", "model_format": "bedrock"},
                  "resolution": {"width": 16, "height": 16},
                  "elements": [
                    {
                      "name": "cube",
                      "type": "cube",
                      "from": [-4, 0, -4],
                      "to": [4, 8, 4],
                      "origin": [0, 0, 0],
                      "uuid": "cube-1",
                      "faces": {
                        "north": {"uv": [0, 0, 16, 16], "texture": 0},
                        "south": {"uv": [0, 0, 16, 16], "texture": 0},
                        "east":  {"uv": [0, 0, 16, 16], "texture": 0},
                        "west":  {"uv": [0, 0, 16, 16], "texture": 0},
                        "up":    {"uv": [0, 0, 16, 16], "texture": 0},
                        "down":  {"uv": [0, 0, 16, 16], "texture": 0}
                      }
                    },
                    {
                      "name": "muzzle",
                      "type": "locator",
                      "position": [0, 16, 16],
                      "rotation": [0, 45, 0],
                      "uuid": "loc-1"
                    }
                  ],
                  "outliner": [
                    {
                      "name": "body",
                      "origin": [0, 0, 0],
                      "uuid": "bone-1",
                      "children": ["cube-1", "loc-1"]
                    }
                  ],
                  "textures": [
                    {"id": "0", "name": "tex", "source": "%s"}
                  ],
                  "sounds": [
                    {"name": "embedded_roar.ogg", "source": "%s"}
                  ],
                  "animations": [
                    {
                      "name": "fire",
                      "length": 0.25,
                      "loop": "once",
                      "animators": {
                        "bone-1": {
                          "name": "body",
                          "type": "bone",
                          "keyframes": [
                            {"channel": "position", "time": 0.0, "data_points": [{"x": 0, "y": 0, "z": 0}]},
                            {"channel": "position", "time": 0.25, "data_points": [{"x": 0, "y": 16, "z": 0}]}
                          ]
                        },
                        "effects": {
                          "name": "effects",
                          "type": "effect",
                          "keyframes": [
                            {
                              "channel": "sound",
                              "time": 0.0,
                              "data_points": [
                                {"effect": "minecraft:block.anvil.land", "locator": "muzzle", "volume": 0.8, "pitch": 1.2, "source": "hostile"},
                                {"effect": "embedded_roar", "locator": "muzzle", "volume": 1.5, "pitch": 0.9}
                              ]
                            },
                            {
                              "channel": "particle",
                              "time": 0.1,
                              "data_points": [
                                {"effect": "demo:muzzle_flash", "locator": "muzzle", "script": "v.radius = 2.5;"}
                              ]
                            },
                            {
                              "channel": "sound",
                              "time": 0.25,
                              "data_points": [
                                {"effect": "custom_boom.ogg", "locator": "muzzle"}
                              ]
                            }
                          ]
                        }
                      }
                    }
                  ]
                }
                """.formatted(pngBase64, fakeOggBase64);
    }

    private static String sampleSnowstormParticle() {
        return """
                {
                  "format_version": "1.10.0",
                  "particle_effect": {
                    "description": {
                      "identifier": "demo:muzzle_flash",
                      "minestom": {"particle": "text_display"}
                    },
                    "components": {
                      "minecraft:emitter_rate_instant": {"num_particles": 3},
                      "minecraft:emitter_lifetime_once": {"active_time": 0.5},
                      "minecraft:emitter_shape_disc": {"radius": "v.radius ?? 1", "surface_only": true},
                      "minecraft:particle_lifetime_expression": {"max_lifetime": 0.5}
                    }
                  }
                }
                """;
    }

    private static final class TestModel extends GenericModelImpl {
        private final String id;

        TestModel(String id) {
            this.id = id;
            setRenderMode(RenderMode.CPU);
        }

        @Override
        public String getId() {
            return id;
        }
    }

    @Test
    void packBuilderBundlesSoundsAndParticlesAndPreservesMultiPointEffectKeyframes(@TempDir Path tempDir) throws IOException {
        Path srcDir = tempDir.resolve("src");
        Path outDir = tempDir.resolve("out");
        Files.createDirectories(srcDir.resolve("sounds"));
        Files.createDirectories(srcDir.resolve("particles"));
        Files.writeString(srcDir.resolve("cannon.bbmodel"), sampleBbmodel(), StandardCharsets.UTF_8);
        Files.writeString(srcDir.resolve("sounds/custom_boom.ogg"), "OggS-file", StandardCharsets.UTF_8);
        Files.writeString(srcDir.resolve("particles/muzzle_flash.particle.json"), sampleSnowstormParticle(), StandardCharsets.UTF_8);
        Files.writeString(srcDir.resolve("particle_atlas.json"), "{}", StandardCharsets.UTF_8);

        PackBuilder.ConfigJson cfg = PackBuilder.generate(srcDir, outDir.resolve("resourcepack"), outDir.resolve("models"));
        Files.writeString(outDir.resolve("model_mappings.json"), cfg.modelMappings(), StandardCharsets.UTF_8);

        // 1. Both standalone .ogg and embedded .bbmodel sounds are bundled + registered in sounds.json
        Path soundsDir = outDir.resolve("resourcepack/assets/worldseed/sounds");
        assertTrue(Files.isRegularFile(soundsDir.resolve("custom_boom.ogg")));
        assertTrue(Files.isRegularFile(soundsDir.resolve("embedded_roar.ogg")));
        Path soundsJsonPath = outDir.resolve("resourcepack/assets/worldseed/sounds.json");
        assertTrue(Files.isRegularFile(soundsJsonPath));
        JsonObject soundsJson = JsonParser.parseString(Files.readString(soundsJsonPath)).getAsJsonObject();
        assertTrue(soundsJson.has("custom_boom"));
        assertTrue(soundsJson.has("embedded_roar"));

        // 2. Particle JSON copied into out/particles/
        assertTrue(Files.isRegularFile(outDir.resolve("particles/muzzle_flash.particle.json")));
        assertTrue(Files.isRegularFile(outDir.resolve("particles/particle_atlas.json")), "the sprites' atlas comes along");

        // 3. Generated animation JSON preserves ALL multi-point effect keyframes + volume/pitch/source
        JsonObject animJson = JsonParser.parseString(
                Files.readString(outDir.resolve("models/cannon.bbmodel/model.animation.json"))).getAsJsonObject();
        JsonArray effects = animJson.getAsJsonObject("animations").getAsJsonObject("fire").getAsJsonArray("effects");
        assertEquals(4, effects.size(), "all 4 data points across 3 keyframes preserved");
        JsonObject first = effects.get(0).getAsJsonObject();
        assertEquals("minecraft:block.anvil.land", first.get("effect").getAsString());
        assertEquals(0.8, first.get("volume").getAsDouble(), 1e-6);
        assertEquals(1.2, first.get("pitch").getAsDouble(), 1e-6);
        assertEquals("hostile", first.get("source").getAsString());
        assertEquals("embedded_roar", effects.get(1).getAsJsonObject().get("effect").getAsString());
        assertEquals("demo:muzzle_flash", effects.get(2).getAsJsonObject().get("effect").getAsString());
        assertEquals("v.radius = 2.5;", effects.get(2).getAsJsonObject().get("script").getAsString());
        assertEquals("custom_boom.ogg", effects.get(3).getAsJsonObject().get("effect").getAsString());

        // 4. Generated geo JSON preserves locator rotation
        JsonObject geoJson = JsonParser.parseString(
                Files.readString(outDir.resolve("models/cannon.bbmodel/model.geo.json"))).getAsJsonObject();
        JsonArray bones = geoJson.getAsJsonArray("minecraft:geometry").get(0).getAsJsonObject().getAsJsonArray("bones");
        JsonObject locBone = null;
        for (var b : bones) {
            if ("muzzle".equals(b.getAsJsonObject().get("name").getAsString())) locBone = b.getAsJsonObject();
        }
        assertNotNull(locBone);
        assertTrue(locBone.get("locator").getAsBoolean());
        assertEquals(-45.0, locBone.getAsJsonArray("rotation").get(1).getAsDouble(), 1e-6);
    }

    @Test
    void soundKeyResolutionCoversVanillaShorthandAndCustomNamespaces() {
        assertEquals(Key.key("minecraft:block.anvil.land"),
                AnimationHandlerImpl.resolveSoundKey(new AnimationEffect("a", AnimationEffect.Type.SOUND, 0, "minecraft:block.anvil.land", null, null)));
        assertEquals(Key.key("minecraft:block.anvil.land"),
                AnimationHandlerImpl.resolveSoundKey(new AnimationEffect("a", AnimationEffect.Type.SOUND, 0, "block.anvil.land", null, null)));
        assertEquals(Key.key("worldseed:custom_boom"),
                AnimationHandlerImpl.resolveSoundKey(new AnimationEffect("a", AnimationEffect.Type.SOUND, 0, "custom_boom.ogg", null, null)));
        assertEquals(Key.key("worldseed:embedded_roar"),
                AnimationHandlerImpl.resolveSoundKey(new AnimationEffect("a", AnimationEffect.Type.SOUND, 0, "Embedded Roar", null, null)));
        assertEquals(Key.key("mygame:laser"),
                AnimationHandlerImpl.resolveSoundKey(new AnimationEffect("a", AnimationEffect.Type.SOUND, 0, "mygame:laser", null, null)));
    }

    @Test
    void cpuAndGpuPathsFireEffectsAtAnimatedLocatorAndAutoDispatchToParticleEmitter(@TempDir Path tempDir) throws IOException {
        Path srcDir = tempDir.resolve("src");
        Path outDir = tempDir.resolve("out");
        Files.createDirectories(srcDir.resolve("particles"));
        Files.writeString(srcDir.resolve("cannon.bbmodel"), sampleBbmodel(), StandardCharsets.UTF_8);
        Files.writeString(srcDir.resolve("particles/muzzle_flash.particle.json"), sampleSnowstormParticle(), StandardCharsets.UTF_8);

        PackBuilder.ConfigJson cfg = PackBuilder.generate(srcDir, outDir.resolve("resourcepack"), outDir.resolve("models"));
        Files.writeString(outDir.resolve("model_mappings.json"), cfg.modelMappings(), StandardCharsets.UTF_8);

        MinecraftServer.init();
        try {
            ParticleEffects manualFx = new ParticleEffects(null);
            ModelEngine.setParticleEffects(manualFx);
            ModelEngine.loadPack(outDir);

            assertTrue(ModelEngine.isParticleEmitterAvailable());
            assertNotNull(manualFx.get("demo:muzzle_flash"), "loadPack must auto-load particles/");

            InstanceContainer instance = MinecraftServer.getInstanceManager().createInstanceContainer();

            // Test BOTH CPU mode (suppressVisuals=false) and GPU mode (suppressVisuals=true)
            for (boolean gpuSuppressed : new boolean[]{false, true}) {
                TestModel model = new TestModel("cannon.bbmodel");
                model.init(instance, new Pos(10, 64, 20));

                // Locator "muzzle" is at Blockbench (0, 16, 16); WSEE rotates Blockbench north (-Z) to Minecraft south (+Z) by 180 deg at yaw=0.
                Point initialLoc = model.getLocator("muzzle");
                assertNotNull(initialLoc);
                assertEquals(10.0, initialLoc.x(), 1e-4);
                assertEquals(65.0, initialLoc.y(), 1e-4);
                assertEquals(19.0, initialLoc.z(), 1e-4);
                // Must agree with getBonePoint on the parent bone at the same quarter-scale geo coordinate
                Point ref = model.getBonePoint("body", new net.minestom.server.coordinate.Vec(0, 4, 4));
                assertEquals(ref.x(), initialLoc.x(), 1e-4);
                assertEquals(ref.y(), initialLoc.y(), 1e-4);
                assertEquals(ref.z(), initialLoc.z(), 1e-4);

                AnimationHandlerImpl handler = new AnimationHandlerImpl(model, true);
                if (gpuSuppressed) {
                    model.setRenderDriver(new ModelRenderDriver() {
                        @Override public boolean suppressesVisualBones() { return true; }
                        @Override public void beforeDraw() {}
                        @Override public void viewerAdded(Player player) {}
                        @Override public void viewerRemoved(Player player) {}
                        @Override public void close() {}
                    });
                }

                List<AnimationEffect> fired = new ArrayList<>();
                List<Point> firedPositions = new ArrayList<>();
                handler.setEffectHandler((m, eff) -> {
                    fired.add(eff);
                    firedPositions.add(m.getLocator(eff.locator()));
                    AnimationHandlerImpl.playDefaultEffect(m, eff);
                });

                handler.playOnce("fire", null);
                var scheduler = MinecraftServer.getSchedulerManager();
                for (int t = 0; t <= 6; t++) {
                    scheduler.processTick();
                    scheduler.processTickEnd();
                    manualFx.tick();
                }

                // All 4 effects fired — including tick 0, tick 2 (particle), and end-of-clip tick 5 (time=0.25)!
                assertEquals(4, fired.size(), "gpu=" + gpuSuppressed + " fired=" + fired);
                assertEquals(AnimationEffect.Type.SOUND, fired.get(0).type());
                assertEquals(0, fired.get(0).tick());
                assertEquals(AnimationEffect.Type.SOUND, fired.get(1).type());
                assertEquals(AnimationEffect.Type.PARTICLE, fired.get(2).type());
                assertEquals(2, fired.get(2).tick());
                assertEquals(AnimationEffect.Type.SOUND, fired.get(3).type());
                assertEquals(5, fired.get(3).tick());

                // Verify locator moved upward during the body bone's Y translation animation (even in GPU mode!)
                assertTrue(firedPositions.get(2).y() > 65.1,
                        "locator must animate upward in gpu=" + gpuSuppressed + ": " + firedPositions.get(2));
                assertTrue(firedPositions.get(3).y() > firedPositions.get(2).y(),
                        "locator continues animating to end of clip in gpu=" + gpuSuppressed);

                // Verify ParticleEmitter spawned and is actively simulating the Snowstorm emitter
                assertTrue(manualFx.activeCount() >= 1, "ParticleEmitter must have active muzzle_flash emitter");

                // Destroying the model must stop & clean up its bound ParticleEmitter handle
                model.destroy();
                manualFx.tick();
                assertEquals(0, manualFx.activeCount(), "destroying model must clean up bound particle emitters");
            }
        } finally {
            MinecraftServer.stopCleanly();
        }
    }

    /** A player that keeps what the server sends. */
    private static Player viewer(InstanceContainer instance, List<ServerPacket> received) {
        PlayerConnection connection = new PlayerConnection() {
            @Override
            public void sendPacket(SendablePacket packet) {
                received.add(SendablePacket.extractServerPacket(ConnectionState.PLAY, packet));
            }

            @Override
            public SocketAddress getRemoteAddress() {
                return new InetSocketAddress(0);
            }
        };
        connection.setServerState(ConnectionState.PLAY);
        Player player = new Player(connection, new GameProfile(UUID.randomUUID(), "viewer"));
        player.setInstance(instance, new Pos(0, 64, 0)).join();
        return player;
    }

    private static long textDisplays(List<ServerPacket> received) {
        return received.stream().filter(p -> p instanceof SpawnEntityPacket spawn && spawn.type() == EntityType.TEXT_DISPLAY).count();
    }

    @Test
    void gpuBurstsAreSimulatedForPlayersInCpuMode(@TempDir Path tempDir) throws Exception {
        Path srcDir = Files.createDirectories(tempDir.resolve("src")), outDir = tempDir.resolve("out");
        Files.writeString(srcDir.resolve("cannon.bbmodel"), sampleBbmodel());
        String burst = sampleSnowstormParticle().replace("\"text_display\"}",
                "\"text_display\", \"gpu\": [{\"preset\": \"spark\", \"count\": 40}]}");
        Files.writeString(srcDir.resolve("muzzle_flash.particle.json"), burst);
        GpuParticleAtlas.of(Key.key("demo", "fx"), List.of(ParticleEffect.parse(burst))).saveManifest(srcDir.resolve("gpu_atlas.json"));
        PackBuilder.ConfigJson cfg = PackBuilder.generate(srcDir, outDir.resolve("resourcepack"), outDir.resolve("models"));
        Files.writeString(outDir.resolve("model_mappings.json"), cfg.modelMappings());
        assertTrue(Files.isRegularFile(outDir.resolve("particles/gpu_atlas.json")), "the shader particles' atlas comes along");

        MinecraftServer.init();
        try {
            ModelEngine.loadPack(outDir);
            InstanceContainer instance = MinecraftServer.getInstanceManager().createInstanceContainer();
            List<ServerPacket> gpuPackets = new ArrayList<>(), cpuPackets = new ArrayList<>(), strangerPackets = new ArrayList<>();
            Player gpu = viewer(instance, gpuPackets), cpu = viewer(instance, cpuPackets);
            viewer(instance, strangerPackets);
            ModelEngine.overridePlayerSettings(cpu.getUuid(), PlayerRenderSettings.defaults().withGpuEnabled(false));
            TestModel model = new TestModel("cannon.bbmodel");
            model.init(instance, new Pos(0, 64, 0));
            model.addViewer(gpu);
            model.addViewer(cpu);
            var effect = new AnimationEffect("fire", AnimationEffect.Type.PARTICLE, 0, "demo:muzzle_flash", "muzzle", null);
            var scheduler = MinecraftServer.getSchedulerManager();

            // What the API guide says turns the bursts off, last.
            for (boolean bursts : new boolean[]{true, false}) {
                if (!bursts) ((ParticleEffects) ModelEngine.getParticleEffects()).setGpuAtlas(null);
                for (var packets : List.of(gpuPackets, cpuPackets, strangerPackets)) packets.clear();
                assertTrue(ParticleEmitterSupport.tryPlay(model, effect));
                for (int i = 0; i < 3; i++) {
                    scheduler.processTick();
                    scheduler.processTickEnd();
                }
                assertEquals(bursts ? 1 : 3, textDisplays(gpuPackets), "one display for the burst, or one for each particle");
                assertEquals(3, textDisplays(cpuPackets), "a player in CPU mode has no shader for it");
                assertEquals(0, textDisplays(strangerPackets), "who does not see the model sees no particles of it");
            }
            for (int i = 0; i < 400 && ((ParticleEffects) ModelEngine.getParticleEffects()).activeCount() > 0; i++) {
                scheduler.processTick();
                scheduler.processTickEnd();
            }
            assertEquals(0, destroyHooks(model), "the model forgets bursts that are over");
            model.destroy();
        } finally {
            ModelEngine.clearAllPlayerSettingsOverrides();
            MinecraftServer.stopCleanly();
        }
    }

    /** What a model does when it is destroyed. */
    private static int destroyHooks(GenericModelImpl model) throws ReflectiveOperationException {
        var field = GenericModelImpl.class.getDeclaredField("destroyHooks");
        field.setAccessible(true);
        return ((List<?>) field.get(model)).size();
    }

    @Test
    void aModelForgetsEffectsThatAreOver(@TempDir Path tempDir) throws Exception {
        Path srcDir = Files.createDirectories(tempDir.resolve("src")), outDir = tempDir.resolve("out");
        Files.writeString(srcDir.resolve("cannon.bbmodel"), sampleBbmodel());
        Files.writeString(srcDir.resolve("muzzle_flash.particle.json"), sampleSnowstormParticle());
        PackBuilder.ConfigJson cfg = PackBuilder.generate(srcDir, outDir.resolve("resourcepack"), outDir.resolve("models"));
        Files.writeString(outDir.resolve("model_mappings.json"), cfg.modelMappings());

        MinecraftServer.init();
        try {
            ParticleEffects fx = new ParticleEffects(null);
            ModelEngine.setParticleEffects(fx);
            ModelEngine.loadPack(outDir);
            TestModel model = new TestModel("cannon.bbmodel");
            model.init(MinecraftServer.getInstanceManager().createInstanceContainer(), new Pos(0, 64, 0));
            int before = destroyHooks(model);
            var effect = new AnimationEffect("fire", AnimationEffect.Type.PARTICLE, 0, "demo:muzzle_flash", "muzzle", null);
            for (int i = 0; i < 5; i++) assertTrue(ParticleEmitterSupport.tryPlay(model, effect));
            fx.tick();
            assertEquals(before + 5, destroyHooks(model), "destroying the model stops effects that still play");
            for (int i = 0; i < 400 && fx.activeCount() > 0; i++) fx.tick();
            assertEquals(0, fx.activeCount(), "the effects are over");
            assertEquals(before, destroyHooks(model));
            model.destroy();
        } finally {
            MinecraftServer.stopCleanly();
        }
    }

    @Test
    void gracefullyFallsBackWhenParticleEmitterIsUnavailable() {
        ParticleEmitterSupport.setEnabledForTesting(false);
        assertFalse(ModelEngine.isParticleEmitterAvailable());
        assertNull(ModelEngine.getParticleEffects());

        MinecraftServer.init();
        try {
            var model = new AnimationReplacementTest.Model();
            // Vanilla particle effect should not throw when ParticleEmitter is absent
            AnimationEffect vanilla = new AnimationEffect("a", AnimationEffect.Type.PARTICLE, 0, "minecraft:flame", null, null);
            assertDoesNotThrow(() -> AnimationHandlerImpl.playDefaultEffect(model, vanilla));

            // Non-vanilla Snowstorm effect id should silently no-op instead of throwing
            AnimationEffect custom = new AnimationEffect("a", AnimationEffect.Type.PARTICLE, 0, "demo:muzzle_flash", null, null);
            assertDoesNotThrow(() -> AnimationHandlerImpl.playDefaultEffect(model, custom));
        } finally {
            MinecraftServer.stopCleanly();
        }
    }

    @Test
    void visualLocatorDelaysByGpuPlaybackLagAndHandlesMultiDrawPerTick(@TempDir Path tempDir) throws IOException {
        Path srcDir = tempDir.resolve("src");
        Path outDir = tempDir.resolve("out");
        Files.createDirectories(srcDir);
        Files.writeString(srcDir.resolve("turret.bbmodel"), sampleBbmodel(), StandardCharsets.UTF_8);

        Path rpDir = outDir.resolve("resourcepack");
        Path modelsDir = outDir.resolve("models");
        var cfg = PackBuilder.generate(srcDir, rpDir, modelsDir);
        Path mappings = outDir.resolve("model_mappings.json");
        Files.writeString(mappings, cfg.modelMappings(), StandardCharsets.UTF_8);

        MinecraftServer.init();
        try {
            ModelEngine.loadMappings(mappings, modelsDir);
            InstanceContainer instance = MinecraftServer.getInstanceManager().createInstanceContainer();
            var model = new GenericModelImpl() {
                @Override public String getId() { return "turret.bbmodel"; }
            };
            model.setRenderMode(RenderMode.CPU);
            model.init(instance, new Pos(0, 64, 0));

            // Simulate a 3-tick lookahead GPU render driver.
            model.setRenderDriver(new ModelRenderDriver() {
                @Override public void beforeDraw() {}
                @Override public boolean suppressesVisualBones() { return true; }
                @Override public int playbackLagTicks() { return 3; }
                @Override public void viewerAdded(net.minestom.server.entity.Player p) {}
                @Override public void viewerRemoved(net.minestom.server.entity.Player p) {}
                @Override public void close() {}
            });

            assertEquals(3, model.getVisualLagTicks());

            // Advance 6 server ticks moving the model +1.0 block in X each tick (with a duplicate draw() on tick 3).
            for (int t = 0; t <= 5; t++) {
                instance.tick(System.currentTimeMillis());
                model.setPosition(new Pos(t * 1.0, 64.0, 0.0));
                model.draw();
                if (t == 3) model.draw(); // duplicate draw within the same worldAge tick must overwrite, not shift!
            }

            // Live locator is at X=5.0.
            assertEquals(5.0, model.getLocator("muzzle").x(), 0.05);
            // Instant particle visual locator (0-tick client interp) must lag by exact 3 ticks -> X=2.0!
            assertEquals(2.0, model.getVisualLocator("muzzle", 0).x(), 0.05);
            // TextDisplay visual locator (1-tick client interp) must lag by 3-1 = 2 ticks -> X=3.0!
            assertEquals(3.0, model.getVisualLocator("muzzle", 1).x(), 0.05);
            assertEquals(3.0, model.getVisualPosition(1).x(), 0.05);
            assertEquals(2.0, model.getVisualPosition(0).x(), 0.05);

            model.destroy();
        } finally {
            MinecraftServer.stopCleanly();
        }
    }
}
