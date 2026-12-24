package ca.atlasengine.multipart.animations;

import net.minestom.server.MinecraftServer;
import net.minestom.server.entity.Player;
import ca.atlasengine.multipart.ModelRenderDriver;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class AnimationTickSchedulingTest {
    static class Handler extends AnimationHandlerImpl {
        Handler(AnimationReplacementTest.Model model) { super(model); }
        @Override protected void loadDefaultAnimations() {}
    }
    static class Driver implements ModelRenderDriver {
        final Handler handler;
        final List<Integer> phases = new ArrayList<>();
        final List<Double> weights = new ArrayList<>();
        boolean defer = true;
        Driver(Handler handler) { this.handler=handler; }
        public boolean animationTickAtEnd() { return defer; }
        public void beforeDraw() {
            var clip=handler.getAnimation("move");
            phases.add(clip.currentTick());weights.add(clip.weight());
        }
        public void viewerAdded(Player player) {}
        public void viewerRemoved(Player player) {}
        public void close() {}
    }
    @Test void lateMutationIsRenderedOnceWithoutAdvancingPhaseOrWeightTwice() {
        MinecraftServer.init();
        try {
            var model=new AnimationReplacementTest.Model();var handler=new Handler(model);
            handler.registerAnimation("move",AnimationReplacementTest.clip(16),0);handler.playRepeat("move");
            var driver=new Driver(handler);model.setRenderDriver(driver);var scheduler=MinecraftServer.getSchedulerManager();
            scheduler.processTick();
            assertTrue(driver.phases.isEmpty());assertEquals(0,handler.getAnimation("move").currentTick());
            // This gameplay mutation occurs after the animation's scheduled tick-start task.
            handler.getAnimation("move").blendTo(0,4);
            scheduler.processTickEnd();
            assertEquals(List.of(0),driver.phases);assertEquals(List.of(1.0),driver.weights);
            assertEquals(1,handler.getAnimation("move").currentTick());assertEquals(.75,handler.getAnimation("move").weight());
            for(int i=0;i<2;i++){scheduler.processTick();scheduler.processTickEnd();}
            assertEquals(List.of(0,1,2),driver.phases);assertEquals(List.of(1.0,.75,.5),driver.weights);
            handler.destroy();
        } finally { MinecraftServer.stopCleanly(); }
    }
    @Test void callbacksRunOnceAndDestructionCancelsAQueuedEndTick() {
        MinecraftServer.init();
        try {
            var model=new AnimationReplacementTest.Model();var handler=new Handler(model);
            var clip=AnimationReplacementTest.clip(16).getAsJsonObject();clip.addProperty("loop",false);clip.addProperty("animation_length",.1);
            clip.add("effects",com.google.gson.JsonParser.parseString("[{\"channel\":\"timeline\",\"time\":0.05,\"effect\":\"strike\"}]"));
            var effects=new AtomicInteger();handler.setEffectHandler((_,effect)->effects.incrementAndGet());
            handler.registerAnimation("move",clip,0);var calls=new AtomicInteger();handler.playOnce("move",calls::incrementAndGet);
            var driver=new Driver(handler);model.setRenderDriver(driver);var scheduler=MinecraftServer.getSchedulerManager();
            for(int i=0;i<4;i++){scheduler.processTick();scheduler.processTickEnd();}
            assertEquals(1,calls.get());assertEquals(1,effects.get());assertEquals(4,driver.phases.size());
            scheduler.processTick();handler.destroy();scheduler.processTickEnd();
            assertEquals(4,driver.phases.size());assertEquals(1,calls.get());assertEquals(1,effects.get());
        } finally { MinecraftServer.stopCleanly(); }
    }
    @Test void aRepeatHiddenByAOneShotFiresNoEffects() {
        MinecraftServer.init();
        try {
            var handler=new Handler(new AnimationReplacementTest.Model());
            var walk=AnimationReplacementTest.clip(4).getAsJsonObject();walk.addProperty("animation_length",.2);
            walk.add("effects",com.google.gson.JsonParser.parseString("[{\"channel\":\"timeline\",\"time\":0.05,\"effect\":\"step\"}]"));
            handler.registerAnimation("walk",walk,2);handler.registerAnimation("idle",AnimationReplacementTest.clip(16),1);
            var once=AnimationReplacementTest.clip(60).getAsJsonObject();once.addProperty("loop",false);once.addProperty("animation_length",3);handler.registerAnimation("look",once,0);
            var steps=new AtomicInteger();handler.setEffectHandler((_,_)->steps.incrementAndGet());
            var scheduler=MinecraftServer.getSchedulerManager();
            handler.playRepeat("walk");
            for(int i=0;i<12;i++){scheduler.processTick();scheduler.processTickEnd();}
            int stopped=steps.get();
            assertTrue(stopped>=2);
            handler.playRepeat("idle",3);handler.playOnce("look",3,null);
            for(int i=0;i<40;i++){scheduler.processTick();scheduler.processTickEnd();}
            assertEquals(stopped,steps.get());
            handler.destroy();
        } finally { MinecraftServer.stopCleanly(); }
    }
    @Test void defaultTimingAndReturningFromDeferredTimingKeepOneUpdatePerTick() {
        MinecraftServer.init();
        try {
            var model=new AnimationReplacementTest.Model();var handler=new Handler(model);
            handler.registerAnimation("move",AnimationReplacementTest.clip(16),0);handler.playRepeat("move");
            var driver=new Driver(handler);driver.defer=false;model.setRenderDriver(driver);var scheduler=MinecraftServer.getSchedulerManager();
            scheduler.processTick();assertEquals(List.of(0),driver.phases);scheduler.processTickEnd();
            driver.defer=true;scheduler.processTick();assertEquals(List.of(0),driver.phases);scheduler.processTickEnd();
            driver.defer=false;scheduler.processTick();scheduler.processTickEnd();
            assertEquals(List.of(0,1,2),driver.phases);assertEquals(3,handler.getAnimation("move").currentTick());
            handler.destroy();
        } finally { MinecraftServer.stopCleanly(); }
    }
}
