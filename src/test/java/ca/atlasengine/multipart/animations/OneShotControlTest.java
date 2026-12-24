package ca.atlasengine.multipart.animations;

import net.minestom.server.MinecraftServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Ending a one-shot early, and changing the repeating clip while a one-shot plays. */
class OneShotControlTest {
    private AnimationTickSchedulingTest.Handler handler;
    private final AtomicInteger finished = new AtomicInteger();

    @BeforeEach
    void start() {
        MinecraftServer.init();
        handler = new AnimationTickSchedulingTest.Handler(new AnimationReplacementTest.Model());
        handler.registerAnimation("idle", AnimationReplacementTest.clip(1), 0);
        handler.registerAnimation("walk", AnimationReplacementTest.clip(2), -1);
        var attack = AnimationReplacementTest.clip(8).getAsJsonObject();
        attack.addProperty("loop", false);
        attack.addProperty("animation_length", 3); // 60 ticks
        handler.registerAnimation("attack", attack, -2);
        handler.playRepeat("idle");
        tick(2);
    }

    @AfterEach
    void stop() {
        handler.destroy();
        MinecraftServer.stopCleanly();
    }

    /** Runs server ticks; while anything plays, the rendered weights must add up to one. */
    private void tick(int ticks) {
        var scheduler = MinecraftServer.getSchedulerManager();
        for (int i = 0; i < ticks; i++) {
            scheduler.processTick();
            scheduler.processTickEnd();
            double sum = handler.renderAnimations().stream().mapToDouble(ModelAnimation::weight).sum();
            assertEquals(1, sum, 1e-9, "weights after tick " + i + ": " + weights());
        }
    }

    private String weights() {
        var out = new StringBuilder();
        for (String name : new String[]{"idle", "walk", "attack"}) {
            var clip = handler.getAnimation(name);
            out.append(name).append('=').append(clip.isPlaying() ? clip.weight() : "off").append(' ');
        }
        return out.toString();
    }

    private void assertOnly(String name) {
        for (String other : new String[]{"idle", "walk", "attack"}) {
            var clip = handler.getAnimation(other);
            if (other.equals(name)) {
                assertTrue(clip.isPlaying(), weights());
                assertEquals(1, clip.weight(), 1e-9, weights());
            } else {
                assertTrue(!clip.isPlaying() || clip.fadedOut(), weights());
            }
        }
    }

    @Test
    void stopOnceFadesBackToTheRepeatAndFiresTheCallback() {
        handler.playOnce("attack", 5, finished::incrementAndGet);
        tick(15);
        assertOnly("attack");

        assertTrue(handler.stopOnce(4));
        tick(2);
        assertEquals("attack", handler.getPlaying());
        assertTrue(handler.getAnimation("attack").weight() < 1, weights());
        assertEquals(0, finished.get());
        tick(4);
        assertEquals(1, finished.get());
        assertEquals("idle", handler.getPlaying());
        assertOnly("idle");
        tick(60);
        assertEquals(1, finished.get());
    }

    @Test
    void stopOnceWithoutBlendCutsOnTheNextTick() {
        handler.playOnce("attack", 5, finished::incrementAndGet);
        tick(15);
        assertTrue(handler.stopOnce(0));
        tick(1);
        assertEquals(1, finished.get());
        assertOnly("idle");
    }

    @Test
    void stopOnceWorksForAOneShotStartedWithoutBlend() {
        handler.playOnce("attack", finished::incrementAndGet);
        tick(10);
        assertTrue(handler.stopOnce(4));
        tick(6);
        assertEquals(1, finished.get());
        assertOnly("idle");
    }

    @Test
    void stopOnceWhileTheOneShotIsStillFadingIn() {
        handler.playOnce("attack", 6, finished::incrementAndGet);
        tick(3);
        assertTrue(handler.stopOnce(4));
        tick(6);
        assertEquals(1, finished.get());
        assertOnly("idle");
    }

    @Test
    void stopOnceIsANoOpWithoutAOneShotOrDuringItsOwnFade() {
        assertFalse(handler.stopOnce(4));
        handler.playOnce("attack", 5, finished::incrementAndGet);
        tick(57); // inside the final five-tick fade
        assertTrue(handler.stopOnce(20));
        tick(4);
        assertEquals(1, finished.get());
        assertOnly("idle");
    }

    @Test
    void repeatChangedDuringAOneShotBecomesTheClipItBlendsBackInto() {
        handler.playOnce("attack", 5, finished::incrementAndGet);
        tick(2); // still fading in
        handler.playRepeat("walk", 8);
        tick(20);
        assertOnly("attack");
        assertEquals("walk", handler.getRepeating());
        tick(40);
        assertEquals(1, finished.get());
        assertOnly("walk");
    }

    @Test
    void repeatChangedWhileTheOneShotFadesOutStillStarts() {
        handler.playOnce("attack", 5, finished::incrementAndGet);
        tick(57);
        handler.playRepeat("walk", 8);
        tick(6);
        assertEquals(1, finished.get());
        assertOnly("walk");
    }

    @Test
    void repeatChangedWithoutBlendWhileTheOneShotFadesOutStillStarts() {
        handler.playOnce("attack", 5, finished::incrementAndGet);
        tick(57);
        handler.playRepeat("walk");
        var scheduler = MinecraftServer.getSchedulerManager();
        for (int i = 0; i < 6; i++) { // an unblended change is a cut, so weights are not checked
            scheduler.processTick();
            scheduler.processTickEnd();
        }
        assertEquals(1, finished.get());
        assertOnly("walk");
    }

    @Test
    void stopOnceThenANewRepeatDuringTheFade() {
        handler.playOnce("attack", 5, finished::incrementAndGet);
        tick(15);
        handler.stopOnce(6);
        tick(2);
        handler.playRepeat("walk", 8);
        tick(8);
        assertEquals(1, finished.get());
        assertOnly("walk");
    }
}
