package ca.atlasengine.multipart.performance;

import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Pos;
import ca.atlasengine.multipart.GenericModelImpl;
import ca.atlasengine.multipart.ModelEngine;
import ca.atlasengine.multipart.RenderMode;
import ca.atlasengine.multipart.animationpack.GpuModelRenderer;
import ca.atlasengine.multipart.animations.AnimationHandlerImpl;
import ca.atlasengine.multipart.animations.BoneAnimation;
import ca.atlasengine.multipart.animations.ModelAnimationClassic;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import ca.atlasengine.multipart.model_bones.PoseSnapshot;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A procedural animation's clock stays inside 16 bits and goes back after about 27 minutes.
 * A GPU_ONLY model must keep animating through the wrap. Plays from
 * {@link TestPack}, with a rig made for it: no model in the repository has a procedural animation.
 */
class ProceduralClockWrapTest {
    private static Object field(Object owner, String name) throws Exception {
        var field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }
    private static Object call(Object owner, String name, Class<?>[] types, Object... arguments) throws Exception {
        var method = owner.getClass().getDeclaredMethod(name, types);
        method.setAccessible(true);
        return method.invoke(owner, arguments);
    }

    @Test void gpuOnlyModelKeepsAnimatingThroughTheProceduralClockWrap() throws Exception {
        Path out = TestPack.inline();
        MinecraftServer.init();
        TestFixtures.Model model = null;
        AnimationHandlerImpl handler = null;
        try {
            TestFixtures.loadModels(out.resolve("assets"), "model_mappings.json");
            ModelEngine.loadRenderPack(out.resolve("render-pack.json"));
            var instance = TestFixtures.loadedInstance();
            model = new TestFixtures.Model(SyntheticRigs.WALKER);
            model.setRenderMode(RenderMode.GPU_ONLY);
            model.init(instance, Pos.ZERO, 1);
            handler = new AnimationHandlerImpl(model, false); // The test drives the ticks itself.
            handler.playRepeat("walk");
            var driver = GenericModelImpl.class.getDeclaredField("renderDriver");
            driver.setAccessible(true);
            var renderer = (GpuModelRenderer) driver.get(model);
            var wire = new Wire(instance, "wrap_viewer");
            model.addViewer(wire.viewer);

            var channels = ModelAnimationClassic.class.getDeclaredField("boneAnimations");
            channels.setAccessible(true);
            BoneAnimation first = null;
            for (var animation : handler.renderAnimations())
                for (Object channel : (Collection<?>) channels.get(animation)) {
                    first = (BoneAnimation) channel;
                    first.resume((short) (Short.MAX_VALUE - 60));
                }
            assertNotNull(first, "The walk animation has bone channels");

            final var m = model; final var h = handler; long[] tick = {0};
            Map<Integer, PoseSnapshot> sent = new HashMap<>();
            for (int i = 0; i < 200; i++) {
                instance.setWorldAge(++tick[0]);
                h.renderAnimations().forEach(a -> a.tick());
                m.draw(); // GPU_ONLY throws here if the GPU path fails.
                wire.tick();
                MinecraftServer.getSchedulerManager().processTickEnd();
                wire.tick();
                // What the client plays three ticks later must be what was animated, wrap included.
                Object runtime = field(renderer, "stream");
                Object stream = runtime == null ? null : field(runtime, "nativeStream");
                if (stream == null) continue;
                int sequence = (int) call(stream, "sequence", new Class<?>[0]);
                sent.put(sequence, (PoseSnapshot) call(stream, "committed", new Class<?>[0]));
                var expected = sent.get(sequence - 3);
                if (expected == null || sequence < 8) continue;
                var played = (PoseSnapshot) call(stream, "pose", new Class<?>[]{double.class}, (double) (sequence - 3));
                for (String bone : expected.boneNames())
                    assertTrue(played.local(bone).rotation().distance(expected.local(bone).rotation()) < 2,
                            "Sequence " + (sequence - 3) + ": " + bone + " plays a curve from before the wrap");
            }
            assertTrue(first.getTick() < 5000, "The clock went back during the run");
        } finally {
            if (handler != null) handler.destroy();
            if (model != null) model.destroy();
            ModelEngine.clearRenderPack();
            MinecraftServer.stopCleanly();
        }
    }
}
