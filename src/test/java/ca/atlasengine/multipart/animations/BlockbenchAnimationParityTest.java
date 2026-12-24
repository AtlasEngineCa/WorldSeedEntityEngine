package ca.atlasengine.multipart.animations;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.Player;
import ca.atlasengine.multipart.GenericModelImpl;
import ca.atlasengine.multipart.ModelLoader;
import ca.atlasengine.multipart.animationpack.RuntimePosePredictor;
import ca.atlasengine.multipart.model_bones.ModelBoneImpl;
import ca.atlasengine.multipart.model_bones.misc.ModelBoneVFX;
import ca.atlasengine.resourcepack.PackBuilder;
import ca.atlasengine.resourcepack.multipart.generator.AnimationGenerator;
import ca.atlasengine.resourcepack.multipart.generator.ModelGenerator;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class BlockbenchAnimationParityTest {

    private static void step(AnimationHandlerImpl handler, int ticks) throws Exception {
        Method tick = AnimationHandlerImpl.class.getDeclaredMethod("tick");
        tick.setAccessible(true);
        for (int i = 0; i < ticks; i++) {
            tick.invoke(handler);
        }
    }

    @Test
    void bezierKeyframesExportEvaluateAccuratelyOnCpuAndGpu() {
        // Author a format 5.0 animation with strong ease-in / ease-out Bezier handles.
        String rawAnim = """
                [
                  {
                    "name": "ease_curve", "length": 1.0, "loop": "once",
                    "animators": {
                      "u1": {
                        "name": "arm", "type": "bone",
                        "keyframes": [
                          {
                            "channel": "rotation", "time": 0.0, "interpolation": "bezier",
                            "data_points": [{"x": 0, "y": 0, "z": 0}],
                            "bezier_right_time": [0.8, 0.5, 0.2],
                            "bezier_right_value": [0, 0, 80]
                          },
                          {
                            "channel": "rotation", "time": 1.0, "interpolation": "bezier",
                            "data_points": [{"x": 100, "y": 0, "z": 100}],
                            "bezier_left_time": [-0.2, -0.5, -0.8],
                            "bezier_left_value": [0, 0, -80]
                          }
                        ]
                      }
                    }
                  }
                ]
                """;
        JsonObject exported = AnimationGenerator.generate(JsonParser.parseString(rawAnim).getAsJsonArray(), false);
        JsonObject animJson = exported.getAsJsonObject("ease_curve");
        JsonObject kf0 = animJson.getAsJsonObject("bones").getAsJsonObject("arm").getAsJsonObject("rotation").getAsJsonObject("0.0");

        // Verify handles were exported and mirrored appropriately for format 5.0 rotation (X/Y negated, Z kept, times unchanged)
        assertTrue(kf0.has("bezier_right_time"));
        assertTrue(kf0.has("bezier_right_value"));
        assertEquals(0.8, kf0.getAsJsonArray("bezier_right_time").get(0).getAsDouble(), 1e-9);
        assertEquals(80.0, kf0.getAsJsonArray("bezier_right_value").get(2).getAsDouble(), 1e-9);

        // Verify analytic cubic Bezier curve on X (ease-in: slow start, fast finish -> at t=0.5, value < 50!)
        // Exact value for P0=(0,0), P1=(0.8,0), P2=(0.8,100), P3=(1,100) at t=0.5:
        double expectedX = Interpolator.evalBezierAxis(0, 100, 1.0, 0.5, 0.8, 0.0, -0.2, 0.0);
        assertTrue(expectedX < 30.0 && expectedX > 5.0, "Strong ease-in at t=0.5 should be well below linear 50, got " + expectedX);

        // Check CPU and GPU (RuntimePosePredictor) sample the EXACT same Bezier curve at integer and fractional ticks!
        var model = new RigModel();
        var handler = new RigHandler(model);
        try {
            handler.registerAnimation("ease_curve", animJson, 0);
            handler.playRepeat("ease_curve");

            var predictor = new RuntimePosePredictor(model, handler, List.of("arm"));
            // t = 0.5s == tick 10
            double gpuMidX = predictor.sample(10.0).local("arm").rotation().x();
            assertEquals(expectedX, gpuMidX, 1e-6, "GPU predictor must evaluate exact Bezier at tick 10");

            // Fractional tick 5.5 (t = 0.275s)
            double expectedFrac = Interpolator.evalBezierAxis(0, 100, 1.0, 0.275, 0.8, 0.0, -0.2, 0.0);
            assertEquals(expectedFrac, predictor.sample(5.5).local("arm").rotation().x(), 1e-6);

            // Seek CPU to 0.5s and verify CPU matches GPU identically
            handler.getAnimation("ease_curve").seek(0.5);
            ModelBoneImpl.beginDrawFrame();
            assertEquals(gpuMidX, model.arm.getPropagatedRotation().x(), 1e-6);
        } finally {
            handler.destroy();
            model.destroy();
        }
    }

    @Test
    void holdOnLastFrameAndTimingMetadataWorkOnCpuAndGpu() throws Exception {
        // Export a Blockbench animation with loop: "hold", start_delay, loop_delay, blend_weight, override
        String raw = """
                [
                  {
                    "name": "sit", "length": 0.5, "loop": "hold",
                    "start_delay": 0.2, "blend_weight": 0.5, "override": true,
                    "animators": {
                      "u1": {
                        "name": "arm", "type": "bone",
                        "keyframes": [
                          {"channel": "rotation", "time": 0.0, "interpolation": "linear", "data_points": [{"x": 0, "y": 0, "z": 0}]},
                          {"channel": "rotation", "time": 0.5, "interpolation": "linear", "data_points": [{"x": 80, "y": 0, "z": 0}]}
                        ]
                      }
                    }
                  },
                  {
                    "name": "delayed_loop", "length": 0.25, "loop": "loop",
                    "loop_delay": 0.25,
                    "animators": {
                      "u1": {
                        "name": "arm", "type": "bone",
                        "keyframes": [
                          {"channel": "rotation", "time": 0.0, "interpolation": "linear", "data_points": [{"x": 0, "y": 0, "z": 0}]},
                          {"channel": "rotation", "time": 0.25, "interpolation": "linear", "data_points": [{"x": 50, "y": 0, "z": 0}]}
                        ]
                      }
                    }
                  },
                  {
                    "name": "custom_clock", "length": 1.0, "loop": "loop",
                    "anim_time_update": "query.anim_time + query.delta_time * 2.0",
                    "animators": {
                      "u1": {
                        "name": "arm", "type": "bone",
                        "keyframes": [
                          {"channel": "rotation", "time": 0.0, "interpolation": "linear", "data_points": [{"x": 0, "y": 0, "z": 0}]},
                          {"channel": "rotation", "time": 1.0, "interpolation": "linear", "data_points": [{"x": 100, "y": 0, "z": 0}]}
                        ]
                      }
                    }
                  }
                ]
                """;
        JsonObject exported = AnimationGenerator.generate(JsonParser.parseString(raw).getAsJsonArray(), false);
        assertEquals("hold_on_last_frame", exported.getAsJsonObject("sit").get("loop").getAsString());
        assertEquals(0.2, exported.getAsJsonObject("sit").get("start_delay").getAsDouble(), 1e-9);
        assertEquals(0.5, exported.getAsJsonObject("sit").get("blend_weight").getAsDouble(), 1e-9);
        assertTrue(exported.getAsJsonObject("sit").get("override").getAsBoolean());
        assertEquals(0.25, exported.getAsJsonObject("delayed_loop").get("loop_delay").getAsDouble(), 1e-9);

        var model = new RigModel();
        var handler = new RigHandler(model);
        try {
            handler.registerAnimation("sit", exported.get("sit"), 0);
            handler.registerAnimation("delayed_loop", exported.get("delayed_loop"), 0);
            handler.registerAnimation("custom_clock", exported.get("custom_clock"), 0);

            ModelAnimation sitAnim = handler.getAnimation("sit");
            assertEquals(LoopMode.HOLD, sitAnim.loopMode());
            assertTrue(sitAnim.isOverride());
            assertEquals(0.5, sitAnim.blendWeight(), 1e-9);

            AtomicInteger completed = new AtomicInteger();
            handler.playOnce("sit", completed::incrementAndGet);

            var predictor = new RuntimePosePredictor(model, handler, List.of("arm"));

            // During start_delay (0.2s = 4 ticks): ticks 0..3 stay at rest (0)
            for (int t = 0; t < 4; t++) {
                ModelBoneImpl.beginDrawFrame();
                assertEquals(0.0, model.arm.getPropagatedRotation().x(), 1e-6, "during start_delay tick " + t);
                assertEquals(0.0, predictor.sample(0).local("arm").rotation().x(), 1e-6);
                step(handler, 1);
            }

            // Advance through the 10 ticks of animation + 10 extra ticks: callback fires once, pose HOLDS at 80 * blend_weight(0.5) = 40!
            step(handler, 20);
            assertEquals(1, completed.get(), "HOLD one-shot must fire completion callback once");
            assertTrue(sitAnim.isPlaying(), "HOLD one-shot must remain active holding final frame");
            ModelBoneImpl.beginDrawFrame();
            assertEquals(40.0, model.arm.getPropagatedRotation().x(), 1e-6, "final frame held with blend_weight 0.5");
            assertEquals(40.0, predictor.sample(0).local("arm").rotation().x(), 1e-6);

            // stopOnce releases the held pose
            assertTrue(handler.stopOnce(0));
            assertFalse(sitAnim.isPlaying());

            // stopOnce also ends a hold clip that has not reached its last frame yet
            handler.playOnce("sit", completed::incrementAndGet);
            step(handler, 8);
            assertTrue(handler.stopOnce(0));
            step(handler, 3);
            assertFalse(sitAnim.isPlaying(), "a stopped hold clip must not go on to hold its last frame");
            assertEquals(2, completed.get());

            // Test loop_delay (length 5 ticks, loop_delay 5 ticks -> holds at 50 during delay, then resets to 0)
            handler.playRepeat("delayed_loop");
            step(handler, 5); // reach tick 5 (value = 50)
            ModelBoneImpl.beginDrawFrame();
            assertEquals(50.0, model.arm.getPropagatedRotation().x(), 1e-6);
            step(handler, 3); // still inside 5-tick loop_delay -> holds at 50!
            ModelBoneImpl.beginDrawFrame();
            assertEquals(50.0, model.arm.getPropagatedRotation().x(), 1e-6);
            step(handler, 3); // loop_delay expired -> wrapped back to 0!
            ModelBoneImpl.beginDrawFrame();
            assertEquals(0.0, model.arm.getPropagatedRotation().x(), 1e-6);

            // Test anim_time_update (2x speed via Molang expression)
            handler.playRepeat("custom_clock");
            step(handler, 5); // 5 ticks * (0.05 * 2) = 0.5s -> 50 degrees!
            ModelBoneImpl.beginDrawFrame();
            assertEquals(50.0, model.arm.getPropagatedRotation().x(), 1e-6);
        } finally {
            handler.destroy();
            model.destroy();
        }
    }

    @Test
    void concurrentMultiLayerStackMaskedOverrideAdditiveAndGpuParity() throws Exception {
        var model = new RigModel();
        var handler = new RigHandler(model);
        try {
            // Base locomotion animates BOTH leg and arm (leg=30, arm=20)
            handler.registerAnimation("walk", JsonParser.parseString("""
                    {
                      "loop": true, "animation_length": 1.0,
                      "bones": {
                        "leg": {"rotation": {"0.0": [-30, 0, 0], "1.0": [-30, 0, 0]}},
                        "arm": {"rotation": {"0.0": [-20, 0, 0], "1.0": [-20, 0, 0]}}
                      }
                    }
                    """), 0);
            // Upper-body wave animates BOTH leg and arm, but we will mask it to ONLY "arm" (arm=90)
            handler.registerAnimation("wave", JsonParser.parseString("""
                    {
                      "loop": true, "animation_length": 1.0,
                      "bones": {
                        "leg": {"rotation": {"0.0": [-99, 0, 0], "1.0": [-99, 0, 0]}},
                        "arm": {"rotation": {"0.0": [-90, 0, 0], "1.0": [-90, 0, 0]}}
                      }
                    }
                    """), 0);
            // Additive recoil on arm (+10)
            handler.registerAnimation("recoil", JsonParser.parseString("""
                    {
                      "loop": true, "animation_length": 1.0,
                      "bones": {
                        "arm": {"rotation": {"0.0": [-10, 0, 0], "1.0": [-10, 0, 0]}}
                      }
                    }
                    """), 0);

            handler.playRepeat("walk");
            handler.playLayer("upper", "wave", LayerOptions.builder()
                    .boneMask(Set.of("arm"))
                    .weight(1.0)
                    .additive(false)
                    .build());
            handler.playLayer("fx", "recoil", LayerOptions.builder()
                    .boneMask("arm")
                    .weight(0.5)
                    .additive(true)
                    .build());

            assertTrue(handler.isLayerPlaying("upper"));
            assertTrue(handler.isLayerPlaying("fx"));
            assertEquals(Set.of("upper", "fx"), handler.getActiveLayers());

            var predictor = new RuntimePosePredictor(model, handler, List.of("arm", "leg"));
            ModelBoneImpl.beginDrawFrame();

            // leg: unaffected by masked layers -> stays at base walk = 30
            assertEquals(30.0, model.leg.getPropagatedRotation().x(), 1e-6);
            assertEquals(30.0, predictor.sample(0).local("leg").rotation().x(), 1e-6);

            // arm: overridden by wave (90) + additive recoil (0.5 * 10 = 5) = 95!
            assertEquals(95.0, model.arm.getPropagatedRotation().x(), 1e-6);
            assertEquals(95.0, predictor.sample(0).local("arm").rotation().x(), 1e-6);

            // Partial override weight: set upper weight to 0.5 -> lerp(walk=20, wave=90, 0.5) + 5 = 55 + 5 = 60!
            handler.setLayerWeight("upper", 0.5, 0);
            ModelBoneImpl.beginDrawFrame();
            assertEquals(60.0, model.arm.getPropagatedRotation().x(), 1e-6);
            assertEquals(60.0, predictor.sample(0).local("arm").rotation().x(), 1e-6);

            // Smooth fade-out of upper layer over 4 ticks, verifying CPU == GPU at every tick
            handler.stopLayer("upper", 4);
            for (int t = 0; t <= 5; t++) {
                ModelBoneImpl.beginDrawFrame();
                double cpuArm = model.arm.getPropagatedRotation().x();
                double gpuArm = predictor.sample(0).local("arm").rotation().x();
                assertEquals(cpuArm, gpuArm, 1e-6, "CPU and GPU must match during layer fade tick " + t);
                step(handler, 1);
            }
            assertFalse(handler.isLayerPlaying("upper"), "faded-out layer must detach cleanly");
            // After upper stopped: arm = base walk (20) + additive recoil (5) = 25
            ModelBoneImpl.beginDrawFrame();
            assertEquals(25.0, model.arm.getPropagatedRotation().x(), 1e-6);
            assertEquals(25.0, predictor.sample(0).local("arm").rotation().x(), 1e-6);

            // stopAll cleans up all layers
            handler.stopAll();
            assertTrue(handler.getActiveLayers().isEmpty());
        } finally {
            handler.destroy();
            model.destroy();
        }
    }

    @Test
    void speedMultiplierAndTimelineSeekWorkOnCpuAndGpu() throws Exception {
        var model = new RigModel();
        var handler = new RigHandler(model);
        try {
            // Linear 0 -> 100 degrees over 1.0s (20 ticks)
            handler.registerAnimation("ramp", JsonParser.parseString("""
                    {
                      "loop": true, "animation_length": 1.0,
                      "bones": {
                        "arm": {"rotation": {"0.0": [0, 0, 0], "1.0": [-100, 0, 0]}}
                      }
                    }
                    """), 0);
            handler.playRepeat("ramp");
            ModelAnimation anim = handler.getAnimation("ramp");
            var predictor = new RuntimePosePredictor(model, handler, List.of("arm"));

            // Half speed (0.5x): 4 server ticks advance 2 animation ticks = 10 degrees
            anim.setSpeed(0.5);
            assertEquals(0.5, anim.getSpeed(), 1e-9);
            assertEquals(10.0, predictor.sample(4.0).local("arm").rotation().x(), 1e-6, "GPU prediction must honor speed 0.5x");
            step(handler, 4);
            ModelBoneImpl.beginDrawFrame();
            assertEquals(10.0, model.arm.getPropagatedRotation().x(), 1e-6);
            assertEquals(10.0, predictor.sample(0).local("arm").rotation().x(), 1e-6);

            // Double speed (2.0x): 3 server ticks advance 6 animation ticks -> total tick 8 = 40 degrees
            anim.setSpeed(2.0);
            assertEquals(40.0, predictor.sample(3.0).local("arm").rotation().x(), 1e-6, "GPU prediction must honor speed 2.0x");
            step(handler, 3);
            ModelBoneImpl.beginDrawFrame();
            assertEquals(40.0, model.arm.getPropagatedRotation().x(), 1e-6);

            // Timeline seek to fractional tick (0.375s = tick 7.5 = 37.5 degrees)
            anim.seek(0.375);
            assertEquals(0.375, anim.currentTimeSeconds(), 1e-9);
            ModelBoneImpl.beginDrawFrame();
            assertEquals(37.5, model.arm.getPropagatedRotation().x(), 1e-6);
            assertEquals(37.5, predictor.sample(0).local("arm").rotation().x(), 1e-6);

            // Speed 0 freezes progression
            anim.setSpeed(0.0);
            step(handler, 5);
            ModelBoneImpl.beginDrawFrame();
            assertEquals(37.5, model.arm.getPropagatedRotation().x(), 1e-6);
        } finally {
            handler.destroy();
            model.destroy();
        }
    }

    @Test
    void boneVisibilityKeyframesToggleVisibilityAndRestoreOnStop() throws Exception {
        String raw = """
                [
                  {
                    "name": "blink", "length": 1.0, "loop": "once",
                    "animators": {
                      "u1": {
                        "name": "arm", "type": "bone",
                        "keyframes": [
                          {"channel": "visibility", "time": 0.0, "data_points": [{"visibility": true}]},
                          {"channel": "visibility", "time": 0.25, "data_points": [{"visibility": false}]},
                          {"channel": "visibility", "time": 0.75, "data_points": [{"visibility": true}]}
                        ]
                      }
                    }
                  }
                ]
                """;
        JsonObject exported = AnimationGenerator.generate(JsonParser.parseString(raw).getAsJsonArray(), false);
        assertTrue(exported.getAsJsonObject("blink").getAsJsonObject("bones").getAsJsonObject("arm").has("visibility"));

        var model = new RigModel();
        var handler = new RigHandler(model);
        try {
            handler.registerAnimation("blink", exported.get("blink"), 0);
            assertTrue(model.isBoneVisible("arm"));

            handler.playRepeat("blink");
            step(handler, 1); // tick 0 drawn -> visible
            assertTrue(model.isBoneVisible("arm"));

            step(handler, 5); // tick 5 (0.25s) -> hidden!
            assertFalse(model.isBoneVisible("arm"), "visibility keyframe at 0.25s must hide bone");

            step(handler, 10); // tick 15 (0.75s) -> visible again!
            assertTrue(model.isBoneVisible("arm"), "visibility keyframe at 0.75s must show bone again");

            // Hide via Molang visibility track and verify stopAll restores original visibility
            handler.registerAnimation("molang_vis", JsonParser.parseString("""
                    {
                      "loop": true, "animation_length": 1.0,
                      "bones": {
                        "leg": {"visibility": {"0.0": "v.show_leg"}}
                      }
                    }
                    """), 0);
            model.setMolangVariable("show_leg", 0.0);
            handler.playLayer("vis_layer", "molang_vis");
            assertFalse(model.isBoneVisible("leg"));

            model.setMolangVariable("show_leg", 1.0);
            step(handler, 1);
            assertTrue(model.isBoneVisible("leg"));

            model.setMolangVariable("show_leg", 0.0);
            step(handler, 1);
            assertFalse(model.isBoneVisible("leg"));

            handler.stopLayer("vis_layer");
            assertTrue(model.isBoneVisible("leg"), "stopping visibility layer must restore original bone visibility");
        } finally {
            handler.destroy();
            model.destroy();
        }
    }

    @Test
    void markersAndCameraLocatorRuntimeApi() {
        String bbmodel = """
                {
                  "meta": {"format_version": "5.0", "model_format": "bedrock", "box_uv": false},
                  "name": "cam_runtime",
                  "resolution": {"width": 16, "height": 16},
                  "elements": [
                    {
                      "uuid": "cam_u", "type": "camera", "name": "boss_cam",
                      "position": [0, 16, 0], "rotation": [10, 20, 0]
                    }
                  ],
                  "outliner": ["cam_u"],
                  "textures": [],
                  "animations": [
                    {
                      "uuid": "a1", "name": "smash", "length": 1.0, "loop": "once",
                      "markers": [
                        {"time": 0.35, "color": 1, "name": "hit_window_open"},
                        {"time": 0.65, "color": 2, "name": "hit_window_close"}
                      ],
                      "animators": {
                        "cam_u": {
                          "name": "boss_cam", "type": "camera",
                          "keyframes": [
                            {"channel": "position", "time": 0.0, "interpolation": "linear", "data_points": [{"x": 0, "y": 0, "z": 0}]},
                            {"channel": "position", "time": 1.0, "interpolation": "linear", "data_points": [{"x": 0, "y": 16, "z": 0}]}
                          ]
                        }
                      }
                    }
                  ]
                }
                """;
        ModelGenerator.BBEntityModel generated = ModelGenerator.generate(new PackBuilder.Model(bbmodel, "cam_runtime", null));

        GenericModelImpl model = new GenericModelImpl() {
            {
                setPosition(Pos.ZERO);
                loadBones(generated.geo(), 1.0f);
            }
            @Override public String getId() { return "cam-runtime"; }
            @Override protected void registerBoneSuppliers() {
                boneSuppliers.put(_ -> true, info -> new ModelBoneVFX(info.pivot(), info.name(), info.rotation(), info.model(), info.scale()));
            }
            @Override public Point getDiff(String boneName) { return null; }
            @Override public Point getOffset(String boneName) { return null; }
        };
        var handler = new RigHandler(model);
        try {
            handler.registerAnimation("smash", generated.animations().getAsJsonObject("animations").get("smash"), 0);
            ModelAnimation smash = handler.getAnimation("smash");

            assertEquals(2, smash.getMarkers().size());
            assertEquals(0.35, smash.getMarkerTime("hit_window_open").orElseThrow(), 1e-9);
            assertEquals(7, smash.getMarkers().get(0).tick());
            assertEquals(0.65, smash.getMarkerTime("hit_window_close").orElseThrow(), 1e-9);
            assertTrue(smash.getMarkerTime("nonexistent").isEmpty());

            // Camera element is queryable via getLocator (position) and getLocatorRotation (Euler degrees)
            handler.playRepeat("smash");
            smash.seek(0.0);
            ModelBoneImpl.beginDrawFrame();
            Point camStart = model.getLocator("boss_cam");
            assertNotNull(camStart);
            assertEquals(1.0, camStart.y(), 1e-6, "16 BB units = 1.0 block height");
            assertNotNull(model.getLocatorRotation("boss_cam"));

            smash.seek(1.0);
            ModelBoneImpl.beginDrawFrame();
            Point camEnd = model.getLocator("boss_cam");
            assertEquals(2.0, camEnd.y(), 1e-6, "animated +16 BB units moves camera to Y=2.0 blocks");
        } finally {
            handler.destroy();
            model.destroy();
        }
    }

    private static final class RigBone extends ModelBoneImpl {
        private boolean visible = true;

        RigBone(String name, GenericModelImpl model) {
            super(Vec.ZERO, name, Vec.ZERO, model, 1f);
        }

        @Override public void setVisible(boolean visible) { this.visible = visible; }
        @Override public boolean isVisible() { return visible; }
        @Override public void draw() {}
        @Override public void setState(String state) {}
        @Override public void addViewer(Player p) {}
        @Override public void removeViewer(Player p) {}
        @Override public void removeGlowing() {}
        @Override public void setGlowing(net.kyori.adventure.util.RGBLike c) {}
        @Override public void removeGlowing(Player p) {}
        @Override public void setGlowing(Player p, net.kyori.adventure.util.RGBLike c) {}
        @Override public void attachModel(ca.atlasengine.multipart.GenericModel m) {}
        @Override public List<ca.atlasengine.multipart.GenericModel> getAttachedModels() { return List.of(); }
        @Override public void detachModel(ca.atlasengine.multipart.GenericModel m) {}
        @Override public void setGlobalRotation(double y, double p) {}
        @Override public Point getPosition() { return Pos.ZERO; }
        @Override public Pos calculatePosition() { return Pos.ZERO; }
        @Override public Point calculateRotation() { return getPropagatedRotation(); }
        @Override public Point calculateScale() { return getPropagatedScale(); }
    }

    private static final class RigModel extends GenericModelImpl {
        final RigBone arm;
        final RigBone leg;

        RigModel() {
            setPosition(Pos.ZERO);
            arm = new RigBone("arm", this);
            leg = new RigBone("leg", this);
            parts.put("arm", arm);
            parts.put("leg", leg);
        }

        @Override public String getId() { return "parity-rig"; }
        @Override protected void registerBoneSuppliers() {}
        @Override public Point getDiff(String boneName) { return null; }
        @Override public Point getOffset(String boneName) { return null; }
        @Override public void triggerAnimationEnd(String animation, AnimationHandler.AnimationDirection direction) {}
    }

    private static final class RigHandler extends AnimationHandlerImpl {
        RigHandler(GenericModelImpl model) { super(model, false); }
        @Override protected void loadDefaultAnimations() {}
    }
}
