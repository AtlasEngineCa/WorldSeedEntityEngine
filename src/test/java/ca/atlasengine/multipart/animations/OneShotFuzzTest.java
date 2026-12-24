package ca.atlasengine.multipart.animations;

import net.minestom.server.MinecraftServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * Random mixes of the calls a combat mob makes (attacks that interrupt attacks, early stops,
 * walk/idle changes) must never leave the model without a full pose: while anything plays,
 * the rendered weights add up to one on every tick.
 */
class OneShotFuzzTest {
    private static final String[] CLIPS = {"idle", "walk", "attack", "slam", "jab"};
    private AnimationTickSchedulingTest.Handler handler;

    @BeforeEach
    void start() {
        MinecraftServer.init();
        handler = new AnimationTickSchedulingTest.Handler(new AnimationReplacementTest.Model());
        handler.registerAnimation("idle", AnimationReplacementTest.clip(1), 0);
        handler.registerAnimation("walk", AnimationReplacementTest.clip(2), -1);
        oneShot("attack", 3, -2);   // 60 ticks
        oneShot("slam", 1.2, -3);   // 24 ticks
        oneShot("jab", 0.4, -4);    // 8 ticks: shorter than most blends
    }

    private void oneShot(String name, double seconds, int priority) {
        var clip = AnimationReplacementTest.clip(8).getAsJsonObject();
        clip.addProperty("loop", false);
        clip.addProperty("animation_length", seconds);
        handler.registerAnimation(name, clip, priority);
    }

    @AfterEach
    void stop() {
        handler.destroy();
        MinecraftServer.stopCleanly();
    }

    private String weights() {
        var out = new StringBuilder();
        for (String name : CLIPS) {
            var clip = handler.getAnimation(name);
            out.append(name).append('=').append(clip.isPlaying() ? clip.weight() : "off").append(' ');
        }
        return out.toString();
    }

    @Test
    void weightsAlwaysAddUpToOne() {
        var scheduler = MinecraftServer.getSchedulerManager();
        for (long seed = 0; seed < 3000; seed++) {
            Random random = new Random(seed);
            handler.stopAll();
            scheduler.processTick();
            scheduler.processTickEnd();
            handler.playRepeat("idle");
            List<String> history = new ArrayList<>();
            for (int tick = 0; tick < 300; tick++) {
                int roll = random.nextInt(100);
                String action = null;
                if (roll < 6) {
                    String clip = new String[]{"attack", "slam", "jab"}[random.nextInt(3)];
                    int blend = new int[]{0, 3, 5}[random.nextInt(3)];
                    action = "playOnce(" + clip + "," + blend + ")";
                    if (blend == 0) handler.playOnce(clip, () -> { });
                    else handler.playOnce(clip, blend, () -> { });
                } else if (roll < 10) {
                    int blend = new int[]{0, 3, 6}[random.nextInt(3)];
                    action = "stopOnce(" + blend + ")";
                    handler.stopOnce(blend);
                } else if (roll < 18) {
                    String clip = random.nextBoolean() ? "walk" : "idle";
                    int blend = random.nextInt(4) == 0 ? 0 : 8;
                    action = "playRepeat(" + clip + "," + blend + ")";
                    if (blend == 0) handler.playRepeat(clip);
                    else handler.playRepeat(clip, blend);
                }
                if (action != null) history.add(tick + ":" + action);
                scheduler.processTick();
                scheduler.processTickEnd();
                double sum = handler.renderAnimations().stream().mapToDouble(ModelAnimation::weight).sum();
                if (Math.abs(sum - 1) > 1e-6) {
                    fail("seed " + seed + " tick " + tick + ": weights add up to " + sum + " (" + weights() + ")\n"
                            + String.join("\n", history.subList(Math.max(0, history.size() - 8), history.size())));
                }
            }
        }
    }
}
