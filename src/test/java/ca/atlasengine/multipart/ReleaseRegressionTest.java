package ca.atlasengine.multipart;

import com.google.gson.JsonParser;
import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.Player;
import net.minestom.server.entity.PlayerSkin;
import net.minestom.server.event.EventDispatcher;
import net.minestom.server.event.player.PlayerPacketEvent;
import net.minestom.server.instance.Instance;
import net.minestom.server.network.packet.client.play.ClientInputPacket;
import net.minestom.server.network.packet.server.SendablePacket;
import net.minestom.server.network.player.GameProfile;
import net.minestom.server.network.player.PlayerConnection;
import ca.atlasengine.gestures.EmotePlayer;
import ca.atlasengine.multipart.animationpack.DisplayPose;
import ca.atlasengine.multipart.animations.AnimationHandler;
import ca.atlasengine.multipart.animations.AnimationHandlerImpl;
import ca.atlasengine.multipart.animations.ModelAnimationClassic;
import ca.atlasengine.multipart.events.ModelDismountEvent;
import ca.atlasengine.multipart.model_bones.BoneEntity;
import ca.atlasengine.multipart.model_bones.ModelBone;
import ca.atlasengine.multipart.mql.MQLPoint;
import ca.atlasengine.multipart.mql.ShaderExpression;
import ca.atlasengine.resourcepack.PackBuilder;
import ca.atlasengine.resourcepack.multipart.generator.GeoGenerator;
import ca.atlasengine.resourcepack.multipart.generator.ModelGenerator;
import ca.atlasengine.resourcepack.multipart.generator.TextureGenerator;
import ca.atlasengine.resourcepack.multipart.parser.ModelParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.StringReader;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ReleaseRegressionTest {
    private static Path fixtureDir;

    /** Compiles the checked-in demo models once (generated outputs are not committed) and loads them. */
    private static synchronized void loadFixtureMappings() throws Exception {
        if (fixtureDir == null) {
            Path dir = java.nio.file.Files.createTempDirectory("wsee-release-fixture");
            var config = PackBuilder.generate(Path.of("src/test/resources/bbmodel"), dir.resolve("resourcepack"), dir.resolve("models"));
            java.nio.file.Files.writeString(dir.resolve("model_mappings.json"), config.modelMappings());
            fixtureDir = dir;
        }
        ModelEngine.loadMappings(fixtureDir.resolve("model_mappings.json"), fixtureDir.resolve("models"));
    }

    @Test
    void modelEngineGetMqlPosHandlesNumberArrayAndObject() {
        var num = ModelEngine.getMQLPos(JsonParser.parseString("3.5")).orElseThrow();
        assertEquals(new Vec(3.5, 3.5, 3.5), num.evaluate(0));

        var arr = ModelEngine.getMQLPos(JsonParser.parseString("[1, 2, 3]")).orElseThrow();
        assertEquals(new Vec(1, 2, 3), arr.evaluate(0));

        var obj = ModelEngine.getMQLPos(JsonParser.parseString("{\"x\":4,\"y\":5,\"z\":6}")).orElseThrow();
        assertEquals(new Vec(4, 5, 6), obj.evaluate(0));
    }

    @Test
    void quaternionToEulerYzxClampsAsinAndNeverProducesNaN() {
        // Slightly above unit norm (x*y + w*z > 0.5) used to trigger Math.asin(>1.0) -> NaN.
        Quaternion q = new Quaternion(0.0, 0.0, 0.7071067812, 0.7071067812);
        var euler = q.toEulerYZX();
        assertTrue(Double.isFinite(euler.x()));
        assertTrue(Double.isFinite(euler.y()));
        assertTrue(Double.isFinite(euler.z()));
    }

    @Test
    void molangScientificNotationArityDepthAndShaderDivisionByZero() {
        var sci = new MQLPoint(JsonParser.parseString("[\"1e-2\", \"2.5E+1\", \"1 + 2 * 3\"]").getAsJsonArray());
        var v = sci.evaluate(0);
        assertEquals(0.01, v.x(), 1e-12);
        assertEquals(25.0, v.y(), 1e-12);
        assertEquals(7.0, v.z(), 1e-12);

        // Missing function arguments compile safely to 0 without runtime IndexOutOfBoundsException.
        var badArity = new MQLPoint(JsonParser.parseString("[\"math.sin()\", \"math.clamp(1, 0)\", 0]").getAsJsonArray());
        assertEquals(Vec.ZERO, badArity.evaluate(0));

        // Deeply nested parentheses must not throw StackOverflowError.
        String deep = "(".repeat(256) + "1" + ")".repeat(256);
        var deepPoint = new MQLPoint(JsonParser.parseString("[\"" + deep + "\", 0, 0]").getAsJsonArray());
        assertEquals(Vec.ZERO, deepPoint.evaluate(0));

        // Division by zero inside trig/clamp must not pass shader validation.
        assertNull(ShaderExpression.compile("math.sin(1 / 0)", 0, 1));
        assertNull(ShaderExpression.compile("math.clamp(1 / 0, 0, 1)", 0, 1));

        // Uppercase source in compileFloat works, and multiply(0) drops source.
        ShaderExpression upper = ShaderExpression.compile("Math.sin(Q.anim_time * 90)", 0, 1);
        assertNotNull(upper);
        assertEquals(1.0, upper.evaluate(20.0), 1e-4);
        ShaderExpression other = ShaderExpression.compile("math.cos(q.anim_time * 90)", 0, 1);
        assertNotNull(upper.multiply(0.0).add(other));
    }

    @Test
    void geoGeneratorScalesCubeInflateOnceNotTwice() {
        JsonObject cube = JsonParser.parseString("""
                {"uuid":"cube-1","type":"cube","from":[0,0,0],"to":[4,4,4],"origin":[0,0,0],"inflate":2.0,"faces":{}}
                """).getAsJsonObject();
        JsonObject root = JsonParser.parseString("""
                {"name":"body","origin":[0,0,0],"children":["cube-1"]}
                """).getAsJsonObject();
        JsonArray elements = new JsonArray();
        elements.add(cube);
        JsonArray outliner = new JsonArray();
        outliner.add(root);
        var bones = GeoGenerator.generate(elements, outliner, Map.of());
        var size = bones.get(0).getAsJsonObject().getAsJsonArray("cubes").get(0).getAsJsonObject().getAsJsonArray("size");
        // Original size 4 + 2*inflate(2) = 8 Blockbench units, scaled once by 0.25 -> 2.0.
        assertEquals(2.0, size.get(0).getAsDouble(), 1e-6);
        assertEquals(2.0, size.get(1).getAsDouble(), 1e-6);
        assertEquals(2.0, size.get(2).getAsDouble(), 1e-6);
    }

    @Test
    void turnSpeedMakesTheModelTurnTowardsTheEntitysFacing() throws Exception {
        MinecraftServer.init();
        try {
            loadFixtureMappings();
            Instance instance = MinecraftServer.getInstanceManager().createInstanceContainer();
            instance.loadChunk(0, 0).join();

            ModelEntity exact = new ModelEntity("gem_golem.bbmodel", instance, new Pos(0, 10, 0, 0, 0));
            assertEquals(0, exact.getTurnSpeed());
            exact.setView(90, 0);
            instance.tick(1);
            exact.tick(1);
            assertEquals(90, exact.getModel().getGlobalRotation(), 1e-6, "without a turn speed the model follows at once");

            ModelEntity smooth = new ModelEntity("gem_golem.bbmodel", instance, new Pos(0, 10, 0, 170, 0));
            smooth.setTurnSpeed(10);
            instance.tick(2);
            smooth.tick(2);
            assertEquals(170, smooth.getModel().getGlobalRotation(), 1e-6);
            smooth.setView(-160, 0); // 30 degrees away, across the +-180 wrap
            instance.tick(3);
            smooth.tick(3); // the entity's new view becomes the facing to turn towards
            double[] expected = {180, -170, -160, -160};
            for (int i = 0; i < expected.length; i++) {
                instance.tick(4 + i);
                smooth.tick(4 + i);
                smooth.getModel().draw(); // a second step in the same tick must not turn it further
                double shown = smooth.getModel().getGlobalRotation();
                assertEquals(expected[i], expected[i] == 180 ? Math.abs(shown) : shown, 1e-6, "tick " + i);
            }
            assertEquals(-160, smooth.getPosition().yaw(), 1e-6, "the entity's own view is not smoothed");

            // Facing the model directly, as most mobs do, is smoothed too.
            GenericModel direct = smooth.getModel();
            smooth.setView(0, 0);
            for (int i = 0; i < 20; i++) {
                instance.tick(10 + i);
                smooth.tick(10 + i);
            }
            assertEquals(0, direct.getGlobalRotation(), 1e-6);
            direct.setGlobalRotation(25);
            assertEquals(0, direct.getGlobalRotation(), 1e-6, "the model turns when it is drawn or ticked");
            direct.draw();
            assertEquals(0, direct.getGlobalRotation(), 1e-6, "this tick's step is already taken");
            direct.setTurnSpeed(0);
            assertEquals(25, direct.getGlobalRotation(), 1e-6, "switching smoothing off finishes the turn");
            direct.setTurnSpeed(10);

            assertThrows(IllegalArgumentException.class, () -> smooth.setTurnSpeed(-1));
            ModelEntity.setDefaultTurnSpeed(15);
            try {
                assertEquals(15, new ModelEntity("gem_golem.bbmodel", instance, new Pos(0, 10, 0)).getTurnSpeed());
                assertEquals(10, smooth.getTurnSpeed(), "existing entities keep their own speed");
            } finally {
                ModelEntity.setDefaultTurnSpeed(0);
            }
            exact.remove();
            smooth.remove();
        } finally {
            MinecraftServer.stopCleanly();
        }
    }

    @Test
    void loadPackExplainsADirectoryThatIsNotAPack(@TempDir Path tempDir) {
        var error = org.junit.jupiter.api.Assertions.assertThrows(java.io.FileNotFoundException.class,
                () -> ModelEngine.loadPack(tempDir));
        org.junit.jupiter.api.Assertions.assertTrue(error.getMessage().contains("wseeGpuPack"), error.getMessage());
    }

    @Test
    void blankTextureFallbackProducesValidPngForModelParser(@TempDir Path tempDir) throws Exception {
        String bbmodel = """
                {
                  "meta": {"format_version": "4.10", "model_format": "bedrock", "box_uv": false},
                  "name": "blank_tex",
                  "resolution": {"width": 16, "height": 16},
                  "elements": [{
                    "name": "c", "type": "cube", "uuid": "c1",
                    "from": [0, 0, 0], "to": [4, 4, 4], "origin": [0, 0, 0],
                    "faces": {
                      "north": {"uv": [0, 0, 4, 4], "texture": 0},
                      "east": {"uv": [0, 0, 4, 4], "texture": 0},
                      "south": {"uv": [0, 0, 4, 4], "texture": 0},
                      "west": {"uv": [0, 0, 4, 4], "texture": 0},
                      "up": {"uv": [0, 0, 4, 4], "texture": 0},
                      "down": {"uv": [0, 0, 4, 4], "texture": 0}
                    }
                  }],
                  "outliner": [{"name": "body", "uuid": "b1", "origin": [0, 0, 0], "children": ["c1"]}],
                  "textures": [{"id": "0", "name": "missing.png", "source": "relative/path.png"}]
                }
                """;
        var generated = ModelGenerator.generate(new PackBuilder.Model(bbmodel, "blank_tex", null));
        TextureGenerator.TextureData tex = generated.textures().get("0");
        assertNotNull(tex);
        assertTrue(tex.value().length > 0, "blank fallback must emit valid PNG bytes, not byte[0]");

        // ModelParser.parse must succeed (including HIT color multiply) without NPE.
        var files = ModelParser.parse(List.of(generated), tempDir);
        assertEquals(2, files.models().size());
    }

    @Test
    void displayPoseEqualityUsesArrayContentsAndFromAffineValidates() {
        DisplayPose a = new DisplayPose(Vec.ZERO, new float[]{0, 0, 0, 1}, Vec.ONE, new float[]{0, 0, 0, 1});
        DisplayPose b = new DisplayPose(Vec.ZERO, new float[]{0, 0, 0, 1}, Vec.ONE, new float[]{0, 0, 0, 1});
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());

        assertThrows(IllegalArgumentException.class, () -> DisplayPose.fromAffine(new double[11]));
        double[] nanAffine = {1, 0, 0, Double.NaN, 0, 1, 0, 0, 0, 0, 1, 0};
        assertThrows(IllegalArgumentException.class, () -> DisplayPose.fromAffine(nanAffine));
    }

    @Test
    void animationHandlerBlendedRepeatRecoveryEqualPriorityAndNullPlayOnceCallback() {
        MinecraftServer.init();
        AnimationHandlerImpl handler = null;
        try {
            GenericModel model = (GenericModel) Proxy.newProxyInstance(
                    GenericModel.class.getClassLoader(),
                    new Class<?>[]{GenericModel.class},
                    (_, method, _) -> switch (method.getName()) {
                        case "getParts" -> List.of(dummyBone());
                        case "getId" -> "test";
                        default -> defaultValue(method.getReturnType());
                    });

            handler = new AnimationHandlerImpl(model) {
                @Override protected void loadDefaultAnimations() {}
            };
            var a = new ModelAnimationClassic("a", 20, 0, Set.of(), Set.of(), true);
            var b = new ModelAnimationClassic("b", 20, 0, Set.of(), Set.of(), true); // same priority as a
            var once = new ModelAnimationClassic("once", 5, -1, Set.of(), Set.of(), false);
            handler.registerAnimation(a);
            handler.registerAnimation(b);
            handler.registerAnimation(once);

            handler.playRepeat("a");
            assertEquals("a", handler.getRepeating());

            // Crossfade between equal-priority animations keeps both during the blend and reports "b" active.
            handler.playRepeat("b", 4);
            assertEquals("b", handler.getRepeating());
            assertEquals(2, handler.renderAnimations().size());

            // Finish fading "a" out, then switch back to "a" without blending: weight must reset to 1.
            a.setWeight(0);
            handler.playRepeat("a");
            assertEquals(1.0, a.weight(), 1e-9);
            assertFalse(a.fadedOut());
            assertEquals("a", handler.getRepeating());

            // Passing null callback to playOnce must not throw NPE.
            AnimationHandlerImpl activeHandler = handler;
            assertDoesNotThrow(() -> activeHandler.playOnce("once", null));
            assertEquals("once", handler.getPlaying());

            // Registering an effects-only animation without "bones" must succeed.
            var effectsOnly = JsonParser.parseString("{\"animation_length\":1.0,\"effects\":[{\"channel\":\"timeline\",\"time\":0.5,\"script\":\"x\"}]}");
            assertDoesNotThrow(() -> activeHandler.registerAnimation("fx_only", effectsOnly, 1));
        } finally {
            if (handler != null) handler.destroy();
            MinecraftServer.stopCleanly();
        }
    }

    @Test
    void reloadMappingsDoesNotDuplicateListenersAndShiftDispatchesDismount() {
        MinecraftServer.init();
        try {
            Instance instance = MinecraftServer.getInstanceManager().createInstanceContainer();
            instance.loadChunk(0, 0).join();

            // Load mappings twice — must not register duplicate global listeners.
            ModelEngine.loadMappings(new StringReader("{}"), Path.of("."));
            ModelEngine.loadMappings(new StringReader("{}"), Path.of("."));

            EmotePlayer emote = new EmotePlayer(instance, new Pos(0, 10, 0, 45f, 30f), new PlayerSkin("", ""));
            assertEquals(0.0, emote.getModel().getPitch(), 1e-9, "EmotePlayer body pitch must stay 0");
            emote.tick(0);
            assertEquals(0.0, emote.getModel().getPitch(), 1e-9);
            assertEquals(30.0f, emote.vanillaAnimationState().headPitch(), 1e-6f);

            // Swing animation advances forward from 1/6 toward 1, then resets to 0.
            emote.swingMainHand();
            assertEquals(1.0f / 6.0f, emote.vanillaAnimationState().attackTime(), 1e-6f);
            emote.tick(1);
            assertEquals(2.0f / 6.0f, emote.vanillaAnimationState().attackTime(), 1e-6f);

            // ModelDismountEvent fires once on ClientInputPacket(shift = true).
            AtomicInteger dismounts = new AtomicInteger();
            emote.getModel().eventNode().addListener(ModelDismountEvent.class, _ -> dismounts.incrementAndGet());

            BoneEntity seat = new BoneEntity(EntityType.ARMOR_STAND, emote.getModel(), "seat");
            seat.setInstance(instance, Pos.ZERO).join();
            PlayerConnection conn = new PlayerConnection() {
                @Override public void sendPacket(SendablePacket packet) {}
                @Override public SocketAddress getRemoteAddress() { return new InetSocketAddress("127.0.0.1", 25565); }
            };
            Player rider = new Player(conn, new GameProfile(UUID.randomUUID(), "rider"));
            rider.setInstance(instance, Pos.ZERO).join();
            seat.addPassenger(rider);

            EventDispatcher.call(new PlayerPacketEvent(rider, new ClientInputPacket(false, false, false, false, false, true, false)));
            assertEquals(1, dismounts.get(), "ModelDismountEvent must fire exactly once even after multiple loadMappings calls");

            rider.remove();
            seat.remove();
            emote.remove();
        } finally {
            MinecraftServer.stopCleanly();
        }
    }

    @Test
    void aSeatCanKeepItsDirectionWhenTheModelTurns() throws Exception {
        MinecraftServer.init();
        try {
            loadFixtureMappings();
            Instance instance = MinecraftServer.getInstanceManager().createInstanceContainer();
            instance.loadChunk(0, 0).join();
            GenericModel model = new ModelEntity(EntityType.ZOMBIE, "gem_golem.bbmodel", instance, new Pos(8, 10, 8), 1).getModel();
            var seat = assertInstanceOf(ca.atlasengine.multipart.model_bones.bone_types.RideableBone.class, model.getPart("seat"));
            var stand = seat.getEntity();
            assertTrue(seat.isFollowModelRotation());
            model.setGlobalRotation(0); model.draw();
            float before = stand.getPosition().yaw();
            model.setGlobalRotation(90); model.draw();
            float turned = stand.getPosition().yaw();
            assertEquals(90, Math.abs(((turned - before) % 360 + 540) % 360 - 180), 0.1);

            seat.setFollowModelRotation(false);
            Pos at = stand.getPosition();
            model.setGlobalRotation(200); model.setPosition(new Pos(9, 10, 8)); model.draw();
            assertEquals(turned, stand.getPosition().yaw(), 1e-4);
            assertFalse(at.samePoint(stand.getPosition()));

            seat.setFollowModelRotation(true); model.draw();
            assertNotEquals(turned, stand.getPosition().yaw(), 1);
        } finally {
            MinecraftServer.stopCleanly();
        }
    }

    @Test
    void v14ApiErgonomicsLifecycleAndZeroJavaxJsonPackBuilder(@TempDir Path tempDir) throws Exception {
        MinecraftServer.init();
        try {
            // Load mappings directly from a Path and verify read-only mapping views.
            loadFixtureMappings();
            assertThrows(UnsupportedOperationException.class, () -> ModelEngine.getOffsetMappings().clear());
            assertThrows(UnsupportedOperationException.class, () -> ModelEngine.getDiffMappings().clear());

            Instance instance = MinecraftServer.getInstanceManager().createInstanceContainer();
            instance.loadChunk(0, 0).join();

            // GenericModel.of + scaled ModelEntity without subclassing GenericModelImpl.
            ModelEntity mob = new ModelEntity(EntityType.ZOMBIE, "gem_golem.bbmodel", instance, new Pos(0, 10, 0), 1.5f);
            GenericModel model = mob.getModel();
            assertEquals("gem_golem.bbmodel", model.getId());
            assertEquals(1.5f, model.getGlobalScale(), 1e-6f);
            assertEquals("normal", model.getRenderState());
            assertTrue(model.isBoneVisible("face"));
            model.setBoneVisible("face", false);
            assertFalse(model.isBoneVisible("face"));

            // AnimationHandler ergonomics + auto-destroy when ModelEntity is removed.
            AnimationHandlerImpl handler = new AnimationHandlerImpl(model);
            assertFalse(handler.getAnimationNames().isEmpty());
            handler.playRepeat("walk");
            assertTrue(handler.isPlaying("walk"));
            assertDoesNotThrow(() -> handler.playOnce("attack"));
            assertTrue(handler.isPlaying("attack"));
            handler.stopAll();
            assertNull(handler.getPlaying());
            assertNull(handler.getRepeating());
            assertFalse(handler.isPlaying("walk"));

            // Removing the entity destroys the model and automatically cancels the handler's scheduler task.
            mob.remove();
            assertTrue(model.isDestroyed());
            var destroyedField = AnimationHandlerImpl.class.getDeclaredField("destroyed");
            destroyedField.setAccessible(true);
            assertTrue((boolean) destroyedField.get(handler), "Model destroy must auto-destroy attached AnimationHandlerImpl");

            // PackBuilder.generate works end-to-end with Gson and declares throws IOException.
            Path bbDir = tempDir.resolve("bb");
            Path rpDir = tempDir.resolve("rp");
            Path dataDir = tempDir.resolve("data");
            java.nio.file.Files.createDirectories(bbDir);
            java.nio.file.Files.copy(Path.of("src/test/resources/bbmodel/gem_golem.bbmodel"), bbDir.resolve("gem_golem.bbmodel"));
            PackBuilder.ConfigJson cfg = PackBuilder.generate(bbDir, rpDir, dataDir);
            assertTrue(cfg.modelMappings().contains("gem_golem.bbmodel"));
        } finally {
            MinecraftServer.stopCleanly();
        }
    }

    @Test
    void autoDestroyCoversOwnerDespawnInstanceUnregisterAndAttachedChildren() throws Exception {
        MinecraftServer.init();
        try {
            loadFixtureMappings();
            var destroyedField = AnimationHandlerImpl.class.getDeclaredField("destroyed");
            destroyedField.setAccessible(true);

            // 1. Plain Minestom entity owner despawn auto-destroys model + handler + attached child.
            Instance instance = MinecraftServer.getInstanceManager().createInstanceContainer();
            instance.loadChunk(0, 0).join();

            var oldOwner = new net.minestom.server.entity.Entity(EntityType.ZOMBIE);
            oldOwner.setInstance(instance, Pos.ZERO).join();
            var owner = new net.minestom.server.entity.Entity(EntityType.ZOMBIE);
            owner.setInstance(instance, Pos.ZERO).join();

            GenericModel parent = GenericModel.of("gem_golem.bbmodel");
            parent.init(instance, Pos.ZERO);
            AnimationHandlerImpl parentHandler = new AnimationHandlerImpl(parent);
            parent.setOwner(oldOwner);
            parent.setOwner(owner);

            // Removing the old owner must NOT destroy the model after rebinding.
            oldOwner.remove();
            assertFalse(parent.isDestroyed());

            GenericModel attachedChild = GenericModel.of("weapon.bbmodel");
            attachedChild.init(instance, Pos.ZERO);
            GenericModel detachedChild = GenericModel.of("weapon.bbmodel");
            detachedChild.init(instance, Pos.ZERO);
            parent.attachModel(attachedChild, "arm_right");
            parent.attachModel(detachedChild, "arm_left");
            parent.detachModel(detachedChild, "arm_left");

            owner.remove();
            assertTrue(parent.isDestroyed(), "Despawning owner entity must auto-destroy model");
            assertTrue((boolean) destroyedField.get(parentHandler), "Auto-destroy must also stop AnimationHandlerImpl");
            assertTrue(attachedChild.isDestroyed(), "Still-attached child models must auto-destroy with parent");
            assertFalse(detachedChild.isDestroyed(), "Detached child models must survive parent destruction");
            assertDoesNotThrow(parent::destroy, "destroy() must be idempotent");

            // 2. Unregistering the instance auto-destroys remaining standalone models + their handlers.
            AnimationHandlerImpl detachedHandler = new AnimationHandlerImpl(detachedChild);
            MinecraftServer.getInstanceManager().unregisterInstance(instance);
            assertTrue(detachedChild.isDestroyed(), "Unregistering instance must auto-destroy standalone models");
            assertTrue((boolean) destroyedField.get(detachedHandler), "Instance unregister must stop handler");
        } finally {
            MinecraftServer.stopCleanly();
        }
    }

    @Test
    void renderModeGpuOnlyIsDefaultAndFailsFastWithCpuAndAutoModes(@TempDir Path tempDir) throws Exception {
        MinecraftServer.init();
        try {
            assertEquals(RenderMode.GPU_ONLY, ModelEngine.getDefaultRenderMode());
            assertThrows(NullPointerException.class, () -> ModelEngine.setDefaultRenderMode(null));

            loadFixtureMappings();
            Instance instance = MinecraftServer.getInstanceManager().createInstanceContainer();
            instance.loadChunk(0, 0).join();

            // Explicit GPU_ONLY without a loaded render pack fails fast.
            GenericModel noPack = GenericModel.of("weapon.bbmodel");
            noPack.setRenderMode(RenderMode.GPU_ONLY);
            noPack.init(instance, Pos.ZERO);
            assertThrows(IllegalStateException.class, () -> new AnimationHandlerImpl(noPack));
            noPack.destroy();

            // Build a minimal valid runtime-only render pack for weapon.bbmodel (1 visual bone: "bone").
            GenericModel probeModel = GenericModel.of("weapon.bbmodel");
            probeModel.init(instance, Pos.ZERO);
            var boneImpl = (ca.atlasengine.multipart.model_bones.ModelBoneImpl) probeModel.getPart("bone");
            var pivot = boneImpl.sampleLocalPose(0, ca.atlasengine.multipart.animations.BoneAnimation::weight).pivot();
            var offset = probeModel.getOffset("bone");
            probeModel.destroy();

            JsonArray palette = new JsonArray();
            for (int i = 0; i < 128; i++) palette.add(i + 4);
            JsonObject boneJson = new JsonObject();
            boneJson.addProperty("name", "bone");
            boneJson.add("parent", com.google.gson.JsonNull.INSTANCE);
            boneJson.add("pivot", JsonParser.parseString("[" + pivot.x() + "," + pivot.y() + "," + pivot.z() + "]"));
            boneJson.add("offset", JsonParser.parseString("[" + offset.x() + "," + offset.y() + "," + offset.z() + "]"));
            boneJson.add("probes", JsonParser.parseString("[[0,0,0]]"));
            JsonArray bonesArr = new JsonArray();
            bonesArr.add(boneJson);

            JsonObject runtimeManifest = new JsonObject();
            runtimeManifest.addProperty("version", 1);
            runtimeManifest.addProperty("model_id", "weapon.bbmodel");
            runtimeManifest.addProperty("scale", 1.0);
            for (String capability : List.of("native_progress", "native_appearance", "native_root", "native_root_track", "native_orbit_clock",
                    "native_outline", "native_bone_glow", "compact_native_pose", "dense_native_history", "sparse_native_pose",
                    "bounded_native_pose", "extended_native_rig", "indexed_native_pose", "packed_native_samples",
                    "piecewise_native_pose", "piecewise_header_table", "native_fractional_steps"))
                runtimeManifest.addProperty(capability, true);
            runtimeManifest.addProperty("native_committed_floor_ticks", 4);
            runtimeManifest.add("palette_ids", palette);
            runtimeManifest.add("bones", bonesArr);
            java.nio.file.Files.writeString(tempDir.resolve("runtime_manifest.json"), runtimeManifest.toString());

            JsonObject index = JsonParser.parseString("""
                    {
                      "version": 1,
                      "models": [{
                        "runtime_only": true,
                        "runtime_manifest": "runtime_manifest.json",
                        "channels": [{"map_id": 784322, "item_model": "worldseed:map_pose"}]
                      }]
                    }
                    """).getAsJsonObject();
            Path indexPath = tempDir.resolve("render-pack.json");
            java.nio.file.Files.writeString(indexPath, index.toString());
            ModelEngine.loadRenderPack(indexPath);

            // 1. Default GPU_ONLY installs GPU driver on matching model and keeps it.
            GenericModel gpuModel = GenericModel.of("weapon.bbmodel");
            gpuModel.init(instance, Pos.ZERO);
            AnimationHandlerImpl gpuHandler = new AnimationHandlerImpl(gpuModel);
            assertTrue(((GenericModelImpl) gpuModel).hasRenderDriver());
            // A texture state the pack lacks is drawn with the normal texture.
            gpuModel.setState("uncompiled_state");
            assertDoesNotThrow(gpuModel::draw);
            assertTrue(((GenericModelImpl) gpuModel).hasRenderDriver());
            gpuHandler.destroy();
            gpuModel.destroy();

            // 2. Model missing from render pack throws immediately under default GPU_ONLY.
            GenericModel missingModel = GenericModel.of("test.bbmodel");
            missingModel.init(instance, Pos.ZERO);
            assertThrows(IllegalStateException.class, () -> new AnimationHandlerImpl(missingModel));
            missingModel.destroy();

            // 3. RenderMode.CPU opts out cleanly without leasing a GPU channel.
            ModelEntity cpuEntity = new ModelEntity(EntityType.ZOMBIE, "test.bbmodel", instance, Pos.ZERO, 1.0f, RenderMode.CPU);
            AnimationHandlerImpl cpuHandler = new AnimationHandlerImpl(cpuEntity.getModel());
            assertFalse(((GenericModelImpl) cpuEntity.getModel()).hasRenderDriver());
            cpuHandler.destroy();
            cpuEntity.remove();

            // 4. RenderMode.AUTO installs the GPU driver as well, and keeps it.
            GenericModel autoModel = GenericModel.of("weapon.bbmodel");
            autoModel.setRenderMode(RenderMode.AUTO);
            autoModel.init(instance, Pos.ZERO);
            AnimationHandlerImpl autoHandler = new AnimationHandlerImpl(autoModel);
            assertTrue(((GenericModelImpl) autoModel).hasRenderDriver());
            autoModel.setState("uncompiled_state");
            assertDoesNotThrow(autoModel::draw);
            assertTrue(((GenericModelImpl) autoModel).hasRenderDriver());
            autoHandler.destroy();
            autoModel.destroy();
        } finally {
            ModelEngine.setDefaultRenderMode(RenderMode.GPU_ONLY);
            ModelEngine.clearRenderPack();
            MinecraftServer.stopCleanly();
        }
    }

    @Test
    void emotePlayerPartsSpawnAtTheirOwnHeightForNewViewers() {
        MinecraftServer.init();
        try {
            Instance instance = MinecraftServer.getInstanceManager().createInstanceContainer();
            instance.loadChunk(0, 0).join();
            EmotePlayer emote = new EmotePlayer(instance, new Pos(0, 10, 0), new PlayerSkin("", ""));

            // Unchanged positions are not resent, so a viewer who joins a standing emote player
            // only ever learns each part's position from its spawn packet.
            List<Double> spawnHeights = new java.util.ArrayList<>();
            PlayerConnection conn = new PlayerConnection() {
                @Override public void sendPacket(SendablePacket packet) {
                    if (packet instanceof net.minestom.server.network.packet.server.play.SpawnEntityPacket spawn)
                        spawnHeights.add(spawn.position().y());
                }
                @Override public SocketAddress getRemoteAddress() { return new InetSocketAddress("127.0.0.1", 25565); }
            };
            Player viewer = new Player(conn, new GameProfile(UUID.randomUUID(), "viewer"));
            for (var entity : instance.getEntities())
                if (entity instanceof BoneEntity bone && bone.getEntityType() == EntityType.ITEM_DISPLAY) bone.updateNewViewer(viewer);

            assertFalse(spawnHeights.isEmpty());
            assertTrue(spawnHeights.stream().anyMatch(y -> y > 11.3), "Head, body and arms spawn 1.4 blocks above the feet: " + spawnHeights);
            assertTrue(spawnHeights.stream().noneMatch(y -> y < 10.5), "No part may spawn at the model origin: " + spawnHeights);
            emote.remove();
        } finally {
            MinecraftServer.stopCleanly();
        }
    }

    private static ModelBone dummyBone() {
        return (ModelBone) Proxy.newProxyInstance(
                ModelBone.class.getClassLoader(), new Class<?>[]{ModelBone.class},
                (_, method, _) -> defaultValue(method.getReturnType()));
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == char.class) return '\0';
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0F;
        return 0D;
    }
}
