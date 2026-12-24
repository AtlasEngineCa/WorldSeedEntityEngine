package ca.atlasengine.multipart.performance;

import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Pos;
import ca.atlasengine.multipart.GenericModelImpl;
import ca.atlasengine.multipart.ModelEngine;
import ca.atlasengine.multipart.RenderMode;
import ca.atlasengine.multipart.animationpack.GpuModelRenderer;
import ca.atlasengine.multipart.animations.AnimationHandlerImpl;
import ca.atlasengine.multipart.model_bones.PoseSnapshot;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The client plays three ticks behind the newest data. The Gem Golem walk has keyframe corners
 * between ticks, so parts of it are sent as one-tick windows; those must still be in the map
 * when the delayed clock reaches them, even though the viewer acknowledged them long before.
 * Plays from {@link TestPack}.
 */
class PlaybackBufferHistoryTest {
    private static Object field(Object owner, String name) throws Exception {
        Field field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }
    private static Object call(Object owner, String name, Class<?>[] types, Object... arguments) throws Exception {
        Method method = owner.getClass().getDeclaredMethod(name, types);
        method.setAccessible(true);
        return method.invoke(owner, arguments);
    }

    @Test void theDelayedClockPlaysEveryTickOfAnAcknowledgedWalk() throws Exception {
        Path out = TestPack.inline();
        MinecraftServer.init();
        TestFixtures.Model model = null;
        AnimationHandlerImpl handler = null;
        try {
            TestFixtures.loadModels(out.resolve("assets"), "model_mappings.json");
            ModelEngine.loadRenderPack(out.resolve("render-pack.json"));
            var instance = TestFixtures.loadedInstance();
            model = new TestFixtures.Model("gem_golem.bbmodel");
            model.setRenderMode(RenderMode.GPU_ONLY);
            model.init(instance, Pos.ZERO, 2);
            handler = new AnimationHandlerImpl(model, false); // The test drives the ticks itself.
            handler.playRepeat("walk");
            var driver = GenericModelImpl.class.getDeclaredField("renderDriver");
            driver.setAccessible(true);
            var renderer = (GpuModelRenderer) driver.get(model);
            var wire = new Wire(instance, "buffer_viewer"); // Acknowledges at once.
            model.addViewer(wire.viewer);

            Map<Integer, PoseSnapshot> sent = new HashMap<>();
            int compared = 0;
            for (int i = 0; i < 80; i++) {
                instance.setWorldAge(i + 1);
                handler.renderAnimations().forEach(a -> a.tick());
                model.draw();
                wire.tick();
                MinecraftServer.getSchedulerManager().processTickEnd();
                wire.tick();
                Object runtime = field(renderer, "stream");
                Object stream = runtime == null ? null : field(runtime, "nativeStream");
                if (stream == null) continue;
                int sequence = (int) call(stream, "sequence", new Class<?>[0]);
                sent.put(sequence, (PoseSnapshot) call(field(runtime, "predictor"), "sample", new Class<?>[]{double.class}, 0d));
                int playing = sequence - 3;
                var expected = sent.get(playing);
                if (expected == null || playing < 4) continue; // The stream starts from a held pose.
                var played = (PoseSnapshot) call(stream, "pose", new Class<?>[]{double.class}, (double) playing);
                for (String bone : expected.boneNames())
                    assertTrue(played.local(bone).translation().distance(expected.local(bone).translation()) < .03,
                            "Tick " + playing + " of " + bone + " was retired before the delayed clock played it");
                compared++;
            }
            assertTrue(compared > 60, "The stream ran");
        } finally {
            if (handler != null) handler.destroy();
            if (model != null) model.destroy();
            ModelEngine.clearRenderPack();
            MinecraftServer.stopCleanly();
        }
    }
}
