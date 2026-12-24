package ca.atlasengine.multipart;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.dialog.Dialog;
import net.minestom.server.entity.Player;
import net.minestom.server.entity.metadata.display.ItemDisplayMeta;
import net.minestom.server.instance.InstanceContainer;
import net.minestom.server.network.ConnectionState;
import net.minestom.server.network.packet.server.SendablePacket;
import net.minestom.server.network.packet.server.play.MapDataPacket;
import net.minestom.server.network.packet.server.play.SetPassengersPacket;
import net.minestom.server.network.packet.server.play.SpawnEntityPacket;
import net.minestom.server.network.player.GameProfile;
import net.minestom.server.network.player.PlayerConnection;
import ca.atlasengine.multipart.animationpack.RuntimePoseTransport;
import ca.atlasengine.multipart.animations.AnimationHandler;
import ca.atlasengine.multipart.animations.AnimationHandlerImpl;
import ca.atlasengine.multipart.animations.LayerOptions;
import ca.atlasengine.multipart.model_bones.ModelBone;
import ca.atlasengine.multipart.model_bones.display_entity.ModelBonePartDisplay;
import ca.atlasengine.multipart.pack.PackChooser;
import ca.atlasengine.multipart.pack.PlayerRenderSettings;
import ca.atlasengine.multipart.pack.ShaderPackProfile;
import ca.atlasengine.resourcepack.PackBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Targeted lifecycle regressions (GPU channel exhaustion, handler replacement, cross-instance
 * ModelEntity transfer, per-viewer gpuEnabled CPU isolation, neutral PackChooser branding,
 * multi-threaded RuntimePoseTransport safety, GPU-parent attached-child lag alignment) plus
 * deterministic multi-seed randomized fuzzing of animations, lifecycle transitions, and
 * edge-case .bbmodel asset parsing.
 */
class WseeLifecycleAndFuzzTest {

    private static final String MODEL_ID = "rig.bbmodel";

    @TempDir
    Path tempDir;

    /** Builds a minimal self-contained 2-bone model + runtime_only GPU render pack in tempDir. */
    private Path buildSyntheticGpuPack(int channels) throws Exception {
        Path bbDir = tempDir.resolve("bb_" + channels + "_" + System.nanoTime());
        Path rpDir = bbDir.resolve("rp");
        Path dataDir = bbDir.resolve("models");
        Files.createDirectories(bbDir);

        String texUrl = pngDataUrl(8, 8, new Color(40, 180, 90, 255));
        String bbmodel = """
                {
                  "meta": {"format_version": "4.0", "model_format": "bedrock", "box_uv": false},
                  "resolution": {"width": 16, "height": 16},
                  "elements": [
                    {
                      "uuid": "c_body", "name": "body_cube", "type": "cube",
                      "from": [-4, 0, -4], "to": [4, 12, 4], "origin": [0, 0, 0],
                      "faces": {
                        "north": {"uv": [0, 0, 8, 8], "texture": 0},
                        "south": {"uv": [0, 0, 8, 8], "texture": 0},
                        "east":  {"uv": [0, 0, 8, 8], "texture": 0},
                        "west":  {"uv": [0, 0, 8, 8], "texture": 0},
                        "up":    {"uv": [0, 0, 8, 8], "texture": 0},
                        "down":  {"uv": [0, 0, 8, 8], "texture": 0}
                      }
                    },
                    {
                      "uuid": "c_arm", "name": "arm_cube", "type": "cube",
                      "from": [4, 6, -2], "to": [10, 12, 2], "origin": [4, 10, 0],
                      "faces": {
                        "north": {"uv": [0, 0, 8, 8], "texture": 0},
                        "south": {"uv": [0, 0, 8, 8], "texture": 0},
                        "east":  {"uv": [0, 0, 8, 8], "texture": 0},
                        "west":  {"uv": [0, 0, 8, 8], "texture": 0},
                        "up":    {"uv": [0, 0, 8, 8], "texture": 0},
                        "down":  {"uv": [0, 0, 8, 8], "texture": 0}
                      }
                    }
                  ],
                  "outliner": [
                    {
                      "uuid": "g_body", "name": "body", "origin": [0, 0, 0],
                      "children": [
                        "c_body",
                        {"uuid": "g_arm", "name": "arm", "origin": [4, 10, 0], "children": ["c_arm"]}
                      ]
                    }
                  ],
                  "textures": [
                    {"id": "0", "name": "rig.png", "width": 8, "height": 8, "source": "%s"}
                  ],
                  "animations": [
                    {
                      "uuid": "a_idle", "name": "idle", "length": 1.0, "loop": "loop",
                      "animators": {
                        "g_body": {"name": "body", "type": "bone", "keyframes": [
                          {"channel": "rotation", "time": 0.0, "interpolation": "linear", "data_points": [{"x": 0, "y": 0, "z": 0}]},
                          {"channel": "rotation", "time": 0.5, "interpolation": "linear", "data_points": [{"x": 0, "y": 15, "z": 0}]},
                          {"channel": "rotation", "time": 1.0, "interpolation": "linear", "data_points": [{"x": 0, "y": 0, "z": 0}]}
                        ]}
                      }
                    },
                    {
                      "uuid": "a_swing", "name": "swing", "length": 0.5, "loop": "once",
                      "animators": {
                        "g_arm": {"name": "arm", "type": "bone", "keyframes": [
                          {"channel": "rotation", "time": 0.0, "interpolation": "linear", "data_points": [{"x": 0, "y": 0, "z": 0}]},
                          {"channel": "rotation", "time": 0.25, "interpolation": "linear", "data_points": [{"x": -60, "y": 0, "z": 0}]},
                          {"channel": "rotation", "time": 0.5, "interpolation": "linear", "data_points": [{"x": 0, "y": 0, "z": 0}]}
                        ]}
                      }
                    },
                    {
                      "uuid": "a_hold", "name": "die", "length": 0.4, "loop": "hold",
                      "animators": {
                        "g_body": {"name": "body", "type": "bone", "keyframes": [
                          {"channel": "rotation", "time": 0.0, "interpolation": "linear", "data_points": [{"x": 0, "y": 0, "z": 0}]},
                          {"channel": "rotation", "time": 0.4, "interpolation": "linear", "data_points": [{"x": 85, "y": 0, "z": 0}]}
                        ]}
                      }
                    }
                  ]
                }
                """.formatted(texUrl);

        Files.writeString(bbDir.resolve(MODEL_ID), bbmodel, StandardCharsets.UTF_8);
        var config = PackBuilder.generate(bbDir, rpDir, dataDir);
        Path mappingsPath = bbDir.resolve("model_mappings.json");
        Files.writeString(mappingsPath, config.modelMappings(), StandardCharsets.UTF_8);
        ModelEngine.loadMappings(mappingsPath, dataDir);

        // Read actual offsets/pivots from the generated model to match RuntimePoseDefinition.validate() exactly.
        GenericModelImpl probe = (GenericModelImpl) GenericModel.of(MODEL_ID);
        InstanceContainer probeInst = loadedInstance();
        probe.init(probeInst, Pos.ZERO, 1.0f);

        JsonObject runtime = new JsonObject();
        runtime.addProperty("version", 1);
        runtime.addProperty("model_id", MODEL_ID);
        runtime.addProperty("scale", 1.0);
        for (String capability : List.of("native_progress", "native_appearance", "native_root", "native_root_track", "native_orbit_clock",
                "native_outline", "native_bone_glow", "compact_native_pose", "dense_native_history", "sparse_native_pose",
                "bounded_native_pose", "extended_native_rig", "indexed_native_pose", "packed_native_samples",
                "piecewise_native_pose", "piecewise_header_table", "native_fractional_steps"))
            runtime.addProperty(capability, true);
        runtime.addProperty("native_committed_floor_ticks", 4);

        JsonArray bonesArr = new JsonArray();
        for (ModelBone part : probe.getParts()) {
            if (!(part instanceof ModelBonePartDisplay display) || display.getEntity() == null) continue;
            JsonObject b = new JsonObject();
            b.addProperty("name", display.getName());
            if (display.getParent() instanceof ModelBonePartDisplay parent && parent.getEntity() != null) {
                b.addProperty("parent", parent.getName());
            } else {
                b.add("parent", com.google.gson.JsonNull.INSTANCE);
            }
            Point piv = display.sampleLocalPose(0.0, _ -> 0.0).pivot();
            if (piv == null) piv = Vec.ZERO;
            Point off = display.getOffset();
            b.add("pivot", vec3(piv));
            b.add("offset", vec3(off));
            JsonArray probes = new JsonArray();
            probes.add(vec3(off));
            probes.add(vec3(off.add(1, 0, 0)));
            probes.add(vec3(off.add(0, 1, 0)));
            probes.add(vec3(off.add(0, 0, 1)));
            b.add("probes", probes);
            bonesArr.add(b);
        }
        runtime.add("bones", bonesArr);
        JsonArray palette = new JsonArray();
        for (int i = 0; i < 128; i++) palette.add(i);
        runtime.add("palette_ids", palette);
        probe.destroy();

        Path runtimeManifest = bbDir.resolve("runtime_manifest.json");
        Files.writeString(runtimeManifest, runtime.toString(), StandardCharsets.UTF_8);

        JsonObject index = new JsonObject();
        index.addProperty("version", 1);
        JsonArray models = new JsonArray();
        JsonObject entry = new JsonObject();
        entry.addProperty("runtime_only", true);
        entry.addProperty("runtime_manifest", runtimeManifest.toAbsolutePath().toString());
        JsonArray chArr = new JsonArray();
        for (int i = 0; i < channels; i++) {
            JsonObject ch = new JsonObject();
            ch.addProperty("map_id", 785000 + i);
            ch.addProperty("item_model", "worldseed:test_rig_ch_" + i);
            chArr.add(ch);
        }
        entry.add("channels", chArr);
        models.add(entry);
        index.add("models", models);

        Path renderPack = bbDir.resolve("render-pack.json");
        Files.writeString(renderPack, index.toString(), StandardCharsets.UTF_8);
        return renderPack;
    }

    /** Issue #1: Channel exhaustion under RenderMode.GPU_ONLY fails immediately at handler install, not on first draw. */
    @Test
    void gpuOnlyChannelExhaustionFailsFastAtHandlerCreation() throws Exception {
        MinecraftServer.init();
        try {
            Path pack = buildSyntheticGpuPack(1);
            ModelEngine.loadRenderPack(pack);
            InstanceContainer inst = loadedInstance();

            GenericModelImpl m1 = (GenericModelImpl) GenericModel.of(MODEL_ID);
            m1.setRenderMode(RenderMode.GPU_ONLY);
            m1.init(inst, Pos.ZERO, 1.0f);
            AnimationHandlerImpl h1 = new AnimationHandlerImpl(m1, false);

            GenericModelImpl m2 = (GenericModelImpl) GenericModel.of(MODEL_ID);
            m2.setRenderMode(RenderMode.GPU_ONLY);
            m2.init(inst, new Pos(4, 0, 0), 1.0f);
            try {
                // Must fail immediately during handler creation before any draw() happens.
                IllegalStateException ex = assertThrows(IllegalStateException.class,
                        () -> new AnimationHandlerImpl(m2, false));
                assertTrue(ex.getMessage().contains("No free GPU channel"), ex.getMessage());
                assertFalse(m2.hasRenderDriver(), "failed GPU_ONLY install must not leave a dangling render driver");

                // Destroying m1 frees the channel so m2 can now succeed immediately.
                m1.destroy();
                AnimationHandlerImpl h2 = new AnimationHandlerImpl(m2, false);
                assertTrue(m2.hasRenderDriver());
                h2.destroy();
            } finally {
                h1.destroy();
                m1.destroy();
                m2.destroy();
                ModelEngine.clearRenderPack();
            }
        } finally {
            MinecraftServer.stopCleanly();
        }
    }

    /** A model that never asks for animations gets no exception, so the console has to say why it is on the CPU, and only once. */
    @Test
    void cpuFallbackIsLoggedOnceWithTheWikiPage() throws Exception {
        var logged = new CopyOnWriteArrayList<String>();
        var logger = java.util.logging.Logger.getLogger("ca.atlasengine.multipart.animationpack.CpuFallback");
        var handler = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord record) { logged.add(record.getMessage()); }
            @Override public void flush() {}
            @Override public void close() {}
        };
        MinecraftServer.init();
        try {
            ModelEngine.loadRenderPack(buildSyntheticGpuPack(2));
            logger.addHandler(handler);
            InstanceContainer inst = loadedInstance();
            for (int copy = 0; copy < 2; copy++) {
                GenericModelImpl model = (GenericModelImpl) GenericModel.of(MODEL_ID);
                model.init(inst, new Pos(copy * 4, 0, 0), 1000f + copy);   // far larger than the pack allows
                model.reportCpuFallback();
                assertFalse(model.hasRenderDriver());
                model.destroy();
            }
            assertEquals(1, logged.size(), logged.toString());
            assertTrue(logged.getFirst().contains("falls back to CPU rendering: Model scale 1000"), logged.getFirst());
            assertTrue(logged.getFirst().contains("/wiki/GPU-Rendering#a-model-is-drawn-on-the-cpu"), logged.getFirst());
            if (System.getenv("NO_COLOR") == null) assertTrue(logged.getFirst().startsWith("\u001B[31m"), "in red");
        } finally {
            logger.removeHandler(handler);
            ModelEngine.clearRenderPack();
            MinecraftServer.stopCleanly();
        }
    }

    /** Channel exhaustion under RenderMode.AUTO overflows cleanly to CPU, stays on CPU permanently, and lets new spawns take freed channels. */
    @Test
    void autoChannelOverflowRendersOnCpuPermanentlyAndNewSpawnsReuseFreedChannel() throws Exception {
        MinecraftServer.init();
        try {
            Path pack = buildSyntheticGpuPack(2);
            ModelEngine.loadRenderPack(pack);
            InstanceContainer inst = loadedInstance();
            List<SendablePacket> sent = new ArrayList<>();
            Player viewer = mockPlayer(inst, sent);

            GenericModelImpl m1 = (GenericModelImpl) GenericModel.of(MODEL_ID);
            GenericModelImpl m2 = (GenericModelImpl) GenericModel.of(MODEL_ID);
            GenericModelImpl m3 = (GenericModelImpl) GenericModel.of(MODEL_ID);
            GenericModelImpl m4 = (GenericModelImpl) GenericModel.of(MODEL_ID);
            m1.setRenderMode(RenderMode.AUTO);
            m2.setRenderMode(RenderMode.AUTO);
            m3.setRenderMode(RenderMode.AUTO);
            m4.setRenderMode(RenderMode.AUTO);

            AnimationHandlerImpl h1 = null, h2 = null, h3 = null, h4 = null;
            try {
                m1.init(inst, new Pos(0, 0, 0), 1.0f);
                h1 = new AnimationHandlerImpl(m1, false);
                m2.init(inst, new Pos(4, 0, 0), 1.0f);
                h2 = new AnimationHandlerImpl(m2, false);
                assertTrue(m1.hasRenderDriver(), "Instance 1 must acquire GPU channel");
                assertTrue(m2.hasRenderDriver(), "Instance 2 must acquire GPU channel");

                // Instance 3 overflows the 2-channel pool in AUTO: must NOT throw and must render on CPU.
                m3.init(inst, new Pos(8, 0, 0), 1.0f);
                h3 = new AnimationHandlerImpl(m3, false);
                assertFalse(m3.hasRenderDriver(), "Overflow instance 3 in AUTO must stay on CPU without a GPU driver");

                m1.addViewer(viewer);
                m2.addViewer(viewer);
                m3.addViewer(viewer);
                h1.playRepeat("idle");
                h2.playRepeat("idle");
                h3.playRepeat("idle");
                for (int t = 0; t < 5; t++) {
                    h1.renderAnimations().forEach(a -> a.tick()); m1.draw();
                    h2.renderAnimations().forEach(a -> a.tick()); m2.draw();
                    h3.renderAnimations().forEach(a -> a.tick()); m3.draw();
                }
                assertFalse(m3.hasRenderDriver(), "Overflow instance 3 must remain on CPU while ticking");

                // Destroying instance 1 frees a GPU channel. Instance 3 MUST stay on CPU (no visible swap),
                // while newly spawned instance 4 picks up the freed GPU channel.
                h1.destroy();
                m1.destroy();
                for (int t = 0; t < 5; t++) {
                    h2.renderAnimations().forEach(a -> a.tick()); m2.draw();
                    h3.renderAnimations().forEach(a -> a.tick()); m3.draw();
                }
                assertFalse(m3.hasRenderDriver(), "Overflow instance 3 must never swap back to GPU after a channel frees");

                m4.init(inst, new Pos(12, 0, 0), 1.0f);
                h4 = new AnimationHandlerImpl(m4, false);
                assertTrue(m4.hasRenderDriver(), "Newly spawned instance 4 must pick up the freed GPU channel");
                m4.addViewer(viewer);
                h4.playRepeat("idle");
                for (int t = 0; t < 3; t++) {
                    h2.renderAnimations().forEach(a -> a.tick()); m2.draw();
                    h3.renderAnimations().forEach(a -> a.tick()); m3.draw();
                    h4.renderAnimations().forEach(a -> a.tick()); m4.draw();
                }
            } finally {
                if (h1 != null) h1.destroy();
                if (h2 != null) h2.destroy();
                if (h3 != null) h3.destroy();
                if (h4 != null) h4.destroy();
                m1.destroy();
                m2.destroy();
                m3.destroy();
                m4.destroy();
                viewer.remove();
                ModelEngine.clearRenderPack();
            }
        } finally {
            MinecraftServer.stopCleanly();
        }
    }

    /** Issue #2: AnimationHandler.destroy() without model.destroy() keeps the model on the GPU, and a new handler takes its only channel over. */
    @Test
    void handlerDestroyKeepsTheModelOnTheGpuAndAllowsReplacement() throws Exception {
        MinecraftServer.init();
        try {
            Path pack = buildSyntheticGpuPack(1);
            ModelEngine.loadRenderPack(pack);
            InstanceContainer inst = loadedInstance();

            GenericModelImpl model = (GenericModelImpl) GenericModel.of(MODEL_ID);
            model.setRenderMode(RenderMode.GPU_ONLY);
            model.init(inst, Pos.ZERO, 1.0f);
            try {
                AnimationHandlerImpl h1 = new AnimationHandlerImpl(model, false);
                h1.playRepeat("idle");
                model.draw();
                assertTrue(model.hasRenderDriver());
                assertTrue(displayBones(model).stream().allMatch(ModelBonePartDisplay::isRenderSuppressed));

                // Destroy handler ONLY (keep model alive).
                h1.destroy();
                var held = model.getRenderDriver();
                assertNotNull(held, "The model stays on the GPU without a handler");
                assertTrue(displayBones(model).stream().allMatch(ModelBonePartDisplay::isRenderSuppressed));
                model.draw();

                // Install a replacement handler on the same live model — must reclaim the freed channel!
                AnimationHandlerImpl h2 = new AnimationHandlerImpl(model, false);
                assertTrue(model.hasRenderDriver(), "replacement handler must install a fresh GPU driver");
                assertNotSame(held, model.getRenderDriver());
                h2.playRepeat("swing");
                model.draw();
                assertTrue(displayBones(model).stream().allMatch(ModelBonePartDisplay::isRenderSuppressed));
                h2.destroy();
            } finally {
                model.destroy();
                ModelEngine.clearRenderPack();
            }
        } finally {
            MinecraftServer.stopCleanly();
        }
    }

    /** A model nobody animates is drawn on the GPU too, and a handler created later takes over. */
    @Test
    void modelWithoutAnimationHandlerRendersOnTheGpu() throws Exception {
        MinecraftServer.init();
        try {
            ModelEngine.loadRenderPack(buildSyntheticGpuPack(1));
            ModelEntity entity = new ModelEntity(MODEL_ID, loadedInstance(), new Pos(0, 1, 0), RenderMode.GPU_ONLY);
            var model = (GenericModelImpl) entity.getModel();
            try {
                MinecraftServer.getSchedulerManager().processTickEnd();
                var held = model.getRenderDriver();
                assertNotNull(held);
                assertTrue(displayBones(model).stream().allMatch(ModelBonePartDisplay::isRenderSuppressed));
                entity.setInstance(loadedInstance(), new Pos(0, 1, 0)).join();
                var moved = model.getRenderDriver();
                assertNotNull(moved, "a move to another world must not end GPU rendering");
                assertNotSame(held, moved);
                assertTrue(displayBones(model).stream().allMatch(ModelBonePartDisplay::isRenderSuppressed));
                MinecraftServer.getSchedulerManager().processTickEnd();
                assertSame(moved, model.getRenderDriver());
                entity.animations().playRepeat("idle");
                assertNotNull(model.getRenderDriver());
                assertNotSame(moved, model.getRenderDriver());
                model.draw();
            } finally {
                entity.remove();
                ModelEngine.clearRenderPack();
            }
        } finally {
            MinecraftServer.stopCleanly();
        }
    }

    /** Issue #3: ModelEntity.setInstance(other, pos) cleanly transfers both CPU & GPU models and rebinds GPU driver. */
    @Test
    void modelEntitySetInstanceMovesBonesAndRebindsGpuDriver() throws Exception {
        MinecraftServer.init();
        try {
            Path pack = buildSyntheticGpuPack(2);
            ModelEngine.loadRenderPack(pack);
            InstanceContainer instA = loadedInstance();
            InstanceContainer instB = loadedInstance();

            ModelEntity entity = new ModelEntity(MODEL_ID, instA, new Pos(0, 1, 0), RenderMode.GPU_ONLY);
            try {
                AnimationHandler anim = entity.animations();
                anim.playRepeat("idle");
                entity.getModel().draw();
                assertSame(instA, entity.getModel().getInstance());
                assertTrue(((GenericModelImpl) entity.getModel()).hasRenderDriver());

                // Move entity to instB.
                Pos target = new Pos(12, 5, -8);
                entity.setInstance(instB, target).join();

                assertSame(instB, entity.getInstance());
                assertSame(instB, entity.getModel().getInstance());
                assertTrue(((GenericModelImpl) entity.getModel()).hasRenderDriver(),
                        "GPU driver must be reinstalled on target instance");
                for (ModelBonePartDisplay bone : displayBones((GenericModelImpl) entity.getModel())) {
                    assertSame(instB, bone.getEntity().getInstance(), "bone " + bone.getName() + " must move to instB");
                    if (bone.getRootCarrier() != null) {
                        assertSame(instB, bone.getRootCarrier().getInstance(), "root carrier must move to instB");
                    }
                }

                // Continuing to draw/animate on instB must stay healthy on GPU.
                instB.setWorldAge(10);
                entity.getModel().draw();
                assertTrue(displayBones((GenericModelImpl) entity.getModel()).stream().allMatch(ModelBonePartDisplay::isRenderSuppressed));
            } finally {
                entity.remove();
                ModelEngine.clearRenderPack();
            }
        } finally {
            MinecraftServer.stopCleanly();
        }
    }

    /** Issue #4: PlayerRenderSettings.gpuEnabled=false isolates that viewer onto CPU while gpuEnabled=true stays GPU. */
    @Test
    void playerWithGpuDisabledReceivesPrivateCpuVisualsWhileGpuPlayerReceivesMaps() throws Exception {
        MinecraftServer.init();
        try {
            Path pack = buildSyntheticGpuPack(1);
            ModelEngine.loadRenderPack(pack);
            InstanceContainer inst = loadedInstance();

            List<SendablePacket> gpuPackets = new CopyOnWriteArrayList<>();
            List<SendablePacket> cpuPackets = new CopyOnWriteArrayList<>();
            Player gpuPlayer = mockPlayer(inst, gpuPackets);
            Player cpuPlayer = mockPlayer(inst, cpuPackets);

            ModelEngine.overridePlayerSettings(gpuPlayer.getUuid(), PlayerRenderSettings.of(ShaderPackProfile.DEFAULT).withGpuEnabled(true));
            ModelEngine.overridePlayerSettings(cpuPlayer.getUuid(), PlayerRenderSettings.of(ShaderPackProfile.DEFAULT).withGpuEnabled(false));

            GenericModelImpl model = (GenericModelImpl) GenericModel.of(MODEL_ID);
            model.setRenderMode(RenderMode.AUTO);
            model.init(inst, Pos.ZERO, 1.0f);
            AnimationHandlerImpl handler = new AnimationHandlerImpl(model, false);
            try {
                handler.playRepeat("idle");
                model.draw();
                model.addViewer(gpuPlayer);
                model.addViewer(cpuPlayer);
                for (int t = 1; t <= 5; t++) {
                    inst.setWorldAge(t);
                    handler.renderAnimations().forEach(a -> a.tick());
                    model.draw();
                }

                long gpuMapCount = gpuPackets.stream().filter(MapDataPacket.class::isInstance).count();
                long cpuMapCount = cpuPackets.stream().filter(MapDataPacket.class::isInstance).count();
                assertTrue(gpuMapCount > 0, "gpuEnabled=true player must receive GPU map packets");
                assertEquals(0, cpuMapCount, "gpuEnabled=false player must NOT receive GPU map packets");
                assertTrue(cpuPackets.size() > 0, "gpuEnabled=false player must receive private CPU display entity packets");
                for (var packets : List.of(gpuPackets, cpuPackets)) {
                    // Every client knows its own player.
                    var spawned = new HashSet<>(Set.of((packets == gpuPackets ? gpuPlayer : cpuPlayer).getEntityId()));
                    for (SendablePacket packet : packets) {
                        if (packet instanceof SpawnEntityPacket spawn) spawned.add(spawn.entityId());
                        if (packet instanceof SetPassengersPacket mount)
                            assertTrue(spawned.contains(mount.vehicleEntityId()), "Passengers sent for an entity the client does not have: " + mount);
                    }
                }
            } finally {
                handler.destroy();
                model.destroy();
                gpuPlayer.remove();
                cpuPlayer.remove();
                ModelEngine.clearPlayerSettingsOverride(gpuPlayer.getUuid());
                ModelEngine.clearPlayerSettingsOverride(cpuPlayer.getUuid());
                ModelEngine.clearRenderPack();
            }
        } finally {
            MinecraftServer.stopCleanly();
        }
    }

    /** Issue #5: PackChooser default dialog uses neutral branding; custom titles are supported. */
    @Test
    void packChooserDefaultDialogHasNeutralBrandingAndSupportsCustomTitle() {
        Dialog defaultDialog = PackChooser.createDialog(false);
        String defaultTitle = PlainTextComponentSerializer.plainText().serialize(defaultDialog.metadata().title());
        assertFalse(defaultTitle.toUpperCase().contains("WORLDSEED"),
                "default library dialog title must not hard-code WORLDSEED branding: " + defaultTitle);
        assertEquals("Choose Graphics Pack", defaultTitle);

        Component custom = Component.text("My Server — Graphics", NamedTextColor.AQUA);
        Dialog branded = PackChooser.createDialog(true, custom);
        assertEquals("My Server — Graphics",
                PlainTextComponentSerializer.plainText().serialize(branded.metadata().title()));
        assertTrue(branded.metadata().canCloseWithEscape());
    }

    /** Issue #7: Multi-threaded concurrent writes to distinct bands sharing one SharedMap are race-free. */
    @Test
    void sharedMapTransportIsSafeUnderConcurrentBandWriters() throws Exception {
        MinecraftServer.init();
        try {
            InstanceContainer inst = loadedInstance();
            var bindings = List.of(
                    new RuntimePoseTransport.Binding(786001, "test:band0", 0, false, 0, 4096),
                    new RuntimePoseTransport.Binding(786001, "test:band1", 0, false, 4096, 4096),
                    new RuntimePoseTransport.Binding(786001, "test:band2", 0, false, 8192, 4096),
                    new RuntimePoseTransport.Binding(786001, "test:band3", 0, false, 12288, 4096)
            );
            var pool = new RuntimePoseTransport.Pool(bindings);
            var channels = new ArrayList<RuntimePoseTransport>();
            for (int i = 0; i < 4; i++) channels.add(pool.acquire(inst).orElseThrow());

            Player viewer = mockPlayer(inst, new CopyOnWriteArrayList<>());
            for (var ch : channels) ch.addViewer(viewer);

            var exec = Executors.newFixedThreadPool(4);
            var failure = new AtomicReference<Throwable>();
            var latch = new CountDownLatch(4);
            try {
                for (int w = 0; w < 4; w++) {
                    final int idx = w;
                    final RuntimePoseTransport ch = channels.get(w);
                    exec.submit(() -> {
                        try {
                            byte[] slot = new byte[RuntimePoseTransport.SLOT_BYTES];
                            for (int iter = 0; iter < 120; iter++) {
                                slot[0] = (byte) ((idx * 31 + iter) & 0x7F);
                                slot[100] = (byte) ((iter * 7) & 0x7F);
                                ch.writeSlot(iter % 2, slot);
                            }
                        } catch (Throwable t) {
                            failure.compareAndSet(null, t);
                        } finally {
                            latch.countDown();
                        }
                    });
                }
                assertTrue(latch.await(10, TimeUnit.SECONDS), "concurrent band writers must not deadlock");
                assertNull(failure.get(), () -> "concurrent band write threw: " + failure.get());
            } finally {
                exec.shutdownNow();
                for (var ch : channels) ch.close();
                viewer.remove();
            }
            assertEquals(4, pool.available(inst));
        } finally {
            MinecraftServer.stopCleanly();
        }
    }

    /** Issue #8: CPU child model attached to a lagged GPU parent follows the parent's delayed visual pose. */
    @Test
    void cpuChildAttachedToGpuParentTracksDelayedVisualPose() throws Exception {
        MinecraftServer.init();
        try {
            Path pack = buildSyntheticGpuPack(1);
            ModelEngine.loadRenderPack(pack);
            InstanceContainer inst = loadedInstance();

            GenericModelImpl parent = (GenericModelImpl) GenericModel.of(MODEL_ID);
            parent.setRenderMode(RenderMode.GPU_ONLY);
            parent.init(inst, new Pos(0, 1, 0), 1.0f);
            AnimationHandlerImpl handler = new AnimationHandlerImpl(parent, false);

            GenericModelImpl weapon = (GenericModelImpl) GenericModel.of(MODEL_ID);
            weapon.setRenderMode(RenderMode.CPU);
            weapon.init(inst, new Pos(0, 1, 0), 0.5f);

            try {
                handler.playRepeat("idle");
                ModelBone arm = parent.getPart("arm");
                assertNotNull(arm);
                arm.attachModel(weapon);

                // Move parent forward 1 block per tick for 6 ticks; verify weapon lags behind live parent position.
                for (int t = 0; t <= 6; t++) {
                    inst.setWorldAge(t);
                    handler.renderAnimations().forEach(a -> a.tick());
                    parent.setPosition(new Pos(t * 2.0, 1.0, 0.0));
                    parent.draw();
                }

                assertEquals(3, parent.getVisualLagTicks(), "GPU parent should report 3-tick playback lag");
                assertEquals(0, weapon.getVisualLagTicks(), "CPU child should have 0 playback lag");

                double liveParentX = parent.getPosition().x(); // 12.0 at t=6
                double weaponX = weapon.getPosition().x();
                // lagDiff = 3, minus 1-tick ItemDisplay interpolation -> delayed by 2 ticks (parentX at t=4 was ~8.0).
                assertTrue(weaponX < liveParentX - 2.0,
                        "CPU child weapon (x=" + weaponX + ") should track delayed GPU hand, not lead at live x=" + liveParentX);
            } finally {
                handler.destroy();
                weapon.destroy();
                parent.destroy();
                ModelEngine.clearRenderPack();
            }
        } finally {
            MinecraftServer.stopCleanly();
        }
    }

    /** Multi-seed randomized fuzzer over animations, layers, blends, transforms, instance moves, and handler replacement. */
    @Test
    void randomizedAnimationAndLifecycleFuzzTest() throws Exception {
        MinecraftServer.init();
        try {
            Path pack = buildSyntheticGpuPack(2);
            ModelEngine.loadRenderPack(pack);
            InstanceContainer instA = loadedInstance();
            InstanceContainer instB = loadedInstance();
            String[] animNames = {"idle", "swing", "die"};

            for (long seed : new long[]{101L, 202L, 303L, 404L, 505L}) {
                SplittableRandom rng = new SplittableRandom(seed);
                RenderMode mode = (seed % 2 == 0) ? RenderMode.AUTO : RenderMode.CPU;
                ModelEntity entity = new ModelEntity(MODEL_ID, instA, new Pos(0, 1, 0), mode);
                GenericModelImpl model = (GenericModelImpl) entity.getModel();
                AnimationHandlerImpl handler = new AnimationHandlerImpl(model, false);
                try {
                    long tick = 0;
                    for (int step = 0; step < 250; step++) {
                        int op = rng.nextInt(16);
                        switch (op) {
                            case 0 -> handler.playRepeat(animNames[rng.nextInt(animNames.length)]);
                            case 1 -> handler.playRepeat(animNames[rng.nextInt(animNames.length)], rng.nextInt(0, 8));
                            case 2 -> handler.playOnce(animNames[rng.nextInt(animNames.length)], rng.nextBoolean(), null);
                            case 3 -> handler.playOnce(animNames[rng.nextInt(animNames.length)], rng.nextInt(0, 6), null);
                            case 4 -> handler.stopOnce(rng.nextInt(0, 4));
                            case 5 -> handler.stopRepeat(animNames[rng.nextInt(animNames.length)]);
                            case 6 -> handler.playLayer("l" + rng.nextInt(3), animNames[rng.nextInt(animNames.length)],
                                    LayerOptions.builder().weight(rng.nextDouble(0.1, 1.0)).transitionTicks(rng.nextInt(0, 4)).build());
                            case 7 -> handler.stopLayer("l" + rng.nextInt(3), rng.nextInt(0, 4));
                            case 8 -> handler.setLayerWeight("l" + rng.nextInt(3), rng.nextDouble(0.0, 1.0), rng.nextInt(0, 4));
                            case 9 -> {
                                var a = handler.getAnimation(animNames[rng.nextInt(animNames.length)]);
                                if (a != null) a.setDirection(switch (rng.nextInt(3)) {
                                    case 0 -> AnimationHandler.AnimationDirection.FORWARD;
                                    case 1 -> AnimationHandler.AnimationDirection.BACKWARD;
                                    default -> AnimationHandler.AnimationDirection.PAUSE;
                                });
                            }
                            case 10 -> {
                                var a = handler.getAnimation(animNames[rng.nextInt(animNames.length)]);
                                if (a != null) a.setDirection(AnimationHandler.AnimationDirection.FORWARD);
                            }
                            case 11 -> model.setState(rng.nextBoolean() ? "normal" : "hit");
                            case 12 -> model.setGlobalScale((float) rng.nextDouble(0.3, 2.5));
                            case 13 -> {
                                model.setGlobalRotation(rng.nextDouble(-360, 360), rng.nextDouble(-45, 45));
                                model.setPosition(new Pos(rng.nextDouble(-10, 10), rng.nextDouble(0, 5), rng.nextDouble(-10, 10)));
                            }
                            case 14 -> {
                                if (rng.nextBoolean()) model.setGlowing(NamedTextColor.AQUA);
                                else model.removeGlowing();
                            }
                            case 15 -> {
                                // Occasionally destroy & replace the handler cleanly on the same model.
                                if (step % 50 == 49) {
                                    handler.destroy();
                                    assertEquals(mode == RenderMode.AUTO, model.hasRenderDriver());
                                    handler = new AnimationHandlerImpl(model, false);
                                }
                            }
                        }

                        // Step 1-2 ticks and verify every bone transform remains finite.
                        int sub = rng.nextInt(1, 3);
                        for (int s = 0; s < sub; s++) {
                            tick++;
                            instA.setWorldAge(tick);
                            instB.setWorldAge(tick);
                            handler.renderAnimations().forEach(a -> a.tick());
                            model.draw();
                            assertAllBonesFinite(model, seed, step);
                        }
                    }
                } finally {
                    handler.destroy();
                    entity.remove();
                }
            }
            ModelEngine.clearRenderPack();
        } finally {
            MinecraftServer.stopCleanly();
        }
    }

    /** Randomized .bbmodel parser fuzzer covering Blockbench 4.0/5.0 edge cases (duplicate texture IDs, blank MoLang, empty faces, negative scales). */
    @Test
    void bbmodelEdgeCaseFuzzParsingAndPlayback() throws Exception {
        MinecraftServer.init();
        try {
            InstanceContainer inst = loadedInstance();
            String greenPng = pngDataUrl(4, 4, new Color(30, 210, 70, 255));
            String clearPng = pngDataUrl(4, 4, new Color(0, 0, 0, 0));

            SplittableRandom rng = new SplittableRandom(9001L);
            Path bbDir = tempDir.resolve("fuzz_bb");
            Path rpDir = tempDir.resolve("fuzz_rp");
            Path dataDir = tempDir.resolve("fuzz_data");
            Files.createDirectories(bbDir);

            String[] edgeValues = {"", "   ", "0", "-1\\n\\n", "math.sin(q.anim_time*90)*10", "1.5"};
            int count = 15;
            for (int i = 0; i < count; i++) {
                boolean v5 = (i % 2 == 0);
                String dupTexId = String.valueOf(rng.nextInt(0, 3));
                String vx = edgeValues[rng.nextInt(edgeValues.length)];
                String vy = edgeValues[rng.nextInt(edgeValues.length)];
                String vz = edgeValues[rng.nextInt(edgeValues.length)];
                double len = rng.nextBoolean() ? 0.0 : 0.5;
                String outlinerAndGroups = v5
                        ? """
                          "groups": [
                            {"uuid": "g1", "name": "root", "origin": [0, 0, 0], "rotation": [0, 0, 0]},
                            {"uuid": "g2", "name": "hitbox", "origin": [0, 0, 0], "rotation": [0, 0, 0]}
                          ],
                          "outliner": [
                            {"uuid": "g1", "children": ["c1"]},
                            {"uuid": "g2", "children": ["c2"]}
                          ],
                          """
                        : """
                          "outliner": [
                            {"uuid": "g1", "name": "root", "origin": [0, 0, 0], "children": ["c1"]},
                            {"uuid": "g2", "name": "hitbox", "origin": [0, 0, 0], "children": ["c2"]}
                          ],
                          """;

                String json = """
                        {
                          "meta": {"format_version": "%s", "model_format": "bedrock", "box_uv": false},
                          "resolution": {"width": 16, "height": 16},
                          "elements": [
                            {
                              "uuid": "c1", "name": "cube1", "type": "cube",
                              "from": [0, 0, 0], "to": [4, 4, 4], "origin": [0, 0, 0],
                              "faces": {
                                "north": {"uv": [0, 0, 4, 4], "texture": 0},
                                "south": {"uv": [0, 0, 4, 4], "texture": 0}
                              }
                            },
                            {
                              "uuid": "c2", "name": "hb", "type": "cube",
                              "from": [0, 0, 0], "to": [6, 6, 6], "origin": [0, 0, 0],
                              "faces": {
                                "north": {"uv": [0, 0, 6, 6], "texture": null}
                              }
                            }
                          ],
                          %s
                          "textures": [
                            {"id": "%s", "name": "body.png", "width": 4, "height": 4, "source": "%s"},
                            {"id": "%s", "name": "alpha.png", "width": 4, "height": 4, "source": "%s"}
                          ],
                          "animations": [
                            {
                              "uuid": "a1", "name": "fuzz_anim", "length": %s, "loop": "loop",
                              "animators": {
                                "g1": {
                                  "name": "root", "type": "bone",
                                  "keyframes": [
                                    {"channel": "rotation", "time": 0, "interpolation": "linear", "data_points": [{"x": "%s", "y": "%s", "z": "%s"}]},
                                    {"channel": "scale", "time": 0, "interpolation": "linear", "data_points": [{"x": "1", "y": "-1\\n\\n", "z": "1"}]}
                                  ]
                                }
                              }
                            }
                          ]
                        }
                        """.formatted(v5 ? "5.0" : "4.0", outlinerAndGroups, dupTexId, greenPng, dupTexId, clearPng, len, vx, vy, vz);
                Files.writeString(bbDir.resolve("fuzz_" + i + ".bbmodel"), json, StandardCharsets.UTF_8);
            }

            var cfg = PackBuilder.generate(bbDir, rpDir, dataDir);
            Path mapPath = tempDir.resolve("fuzz_mappings.json");
            Files.writeString(mapPath, cfg.modelMappings(), StandardCharsets.UTF_8);
            ModelEngine.loadMappings(mapPath, dataDir);

            for (int i = 0; i < count; i++) {
                String id = "fuzz_" + i + ".bbmodel";
                // Untextured hitbox JSON must never be emitted.
                assertFalse(Files.exists(rpDir.resolve("assets/worldseed/models/mobs/" + id + "/normal/hitbox.json")));
                // Texture 0 must remain opaque green body, never overwritten by duplicate-id alpha.png.
                BufferedImage img0 = ImageIO.read(rpDir.resolve("assets/worldseed/textures/item/" + id + "/normal/0.png").toFile());
                assertEquals(255, (img0.getRGB(0, 0) >>> 24) & 0xFF, id + " texture 0 must remain opaque");

                GenericModelImpl model = (GenericModelImpl) GenericModel.of(id);
                model.setRenderMode(RenderMode.CPU);
                model.init(inst, Pos.ZERO, 1.0f);
                AnimationHandlerImpl handler = new AnimationHandlerImpl(model, false);
                try {
                    handler.playRepeat("fuzz_anim");
                    for (int t = 0; t < 5; t++) {
                        handler.renderAnimations().forEach(a -> a.tick());
                        model.draw();
                        assertAllBonesFinite(model, 9001L, i * 10 + t);
                    }
                } finally {
                    handler.destroy();
                    model.destroy();
                }
            }
        } finally {
            MinecraftServer.stopCleanly();
        }
    }

    private static void assertAllBonesFinite(GenericModelImpl model, long seed, int step) {
        for (ModelBone bone : model.getParts()) {
            Point p = bone.getPosition();
            assertTrue(Double.isFinite(p.x()) && Double.isFinite(p.y()) && Double.isFinite(p.z()),
                    "Non-finite bone position seed=" + seed + " step=" + step + " bone=" + bone.getName());
            if (bone.getEntity() != null && bone.getEntity().getEntityMeta() instanceof ItemDisplayMeta im) {
                Point sc = im.getScale();
                Point tr = im.getTranslation();
                assertTrue(Double.isFinite(sc.x()) && Double.isFinite(sc.y()) && Double.isFinite(sc.z()),
                        "Non-finite display scale seed=" + seed + " step=" + step);
                assertTrue(Double.isFinite(tr.x()) && Double.isFinite(tr.y()) && Double.isFinite(tr.z()),
                        "Non-finite display translation seed=" + seed + " step=" + step);
            }
        }
    }

    private static List<ModelBonePartDisplay> displayBones(GenericModelImpl model) {
        return model.getParts().stream()
                .filter(ModelBonePartDisplay.class::isInstance)
                .map(ModelBonePartDisplay.class::cast)
                .filter(b -> b.getEntity() != null)
                .toList();
    }

    private static InstanceContainer loadedInstance() {
        InstanceContainer inst = MinecraftServer.getInstanceManager().createInstanceContainer();
        for (int cx = -2; cx <= 2; cx++) {
            for (int cz = -2; cz <= 2; cz++) {
                inst.loadChunk(cx, cz).join();
            }
        }
        return inst;
    }

    private static Player mockPlayer(InstanceContainer inst, List<SendablePacket> sent) {
        PlayerConnection conn = new PlayerConnection() {
            @Override public void sendPacket(SendablePacket packet) { sent.add(packet); }
            @Override public SocketAddress getRemoteAddress() { return new InetSocketAddress("127.0.0.1", 0); }
            @Override public boolean isOnline() { return true; }
            @Override public ConnectionState getConnectionState() { return ConnectionState.PLAY; }
        };
        Player player = new Player(conn, new GameProfile(UUID.randomUUID(), "Test" + Math.abs(conn.hashCode() % 10000)));
        player.setInstance(inst, Pos.ZERO).join();
        return player;
    }

    private static JsonArray vec3(Point p) {
        JsonArray a = new JsonArray();
        a.add(p.x());
        a.add(p.y());
        a.add(p.z());
        return a;
    }

    private static String pngDataUrl(int w, int h, Color color) throws Exception {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setColor(color);
        g.fillRect(0, 0, w, h);
        g.dispose();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", baos);
        return "data:image/png;base64," + Base64.getEncoder().encodeToString(baos.toByteArray());
    }
}
