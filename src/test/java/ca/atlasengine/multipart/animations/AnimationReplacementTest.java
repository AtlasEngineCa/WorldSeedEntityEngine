package ca.atlasengine.multipart.animations;

import com.google.gson.JsonParser;
import net.minestom.server.coordinate.*;
import ca.atlasengine.multipart.GenericModelImpl;
import ca.atlasengine.multipart.model_bones.misc.ModelBoneVFX;
import org.junit.jupiter.api.Test;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class AnimationReplacementTest {
    static class Bone extends ModelBoneVFX {
        Bone(Model model) { super(Vec.ZERO,"arm",Vec.ZERO,model,1); }
        int channelCount() { return allAnimations.size(); }
    }
    static class Model extends GenericModelImpl {
        final String id="replacement-"+UUID.randomUUID();
        final Bone arm=new Bone(this);
        Model() {setPosition(Pos.ZERO);parts.put("arm",arm);}
        ca.atlasengine.multipart.model_bones.misc.ModelBoneHitbox installHitbox() {
            var cubes=JsonParser.parseString("[{\"origin\":[0,0,0],\"size\":[4,8,12]}]").getAsJsonArray();
            var box=new ca.atlasengine.multipart.model_bones.misc.ModelBoneHitbox(Vec.ZERO,"arm",Vec.ZERO,this,Vec.ZERO,0,0,cubes,true,1);
            parts.put("arm",box);
            instance=net.minestom.server.MinecraftServer.getInstanceManager().createInstanceContainer();
            for(int x=-1;x<=1;x++)for(int z=-1;z<=1;z++)instance.loadChunk(x,z).join();
            box.spawn(instance,getPosition()).join();
            return box;
        }
        @Override public String getId(){return id;}
        @Override public Point getOffset(String name){return Vec.ZERO;}
        @Override public Point getDiff(String name){return null;}
    }
    static class Handler extends AnimationHandlerImpl {
        Handler(Model model) {super(model,false);}
        @Override protected void loadDefaultAnimations() {}
    }
    static com.google.gson.JsonElement clip(int displacement) {
        return JsonParser.parseString("""
            {"animation_length":1,"loop":true,"bones":{"arm":{"position":{"0":[%d,0,0],"1":[%d,0,0]}}}}
            """.formatted(displacement,displacement));
    }

    @Test void repeatedReplacementReleasesOldChannelsAndStartsNewDefinitionStopped() {
        var model=new Model();var handler=new Handler(model);
        handler.registerAnimation("move",clip(16),0);handler.playRepeat("move");
        assertEquals(-4,model.arm.applyTransform(Vec.ZERO).x(),1e-12);
        for(int i=1;i<=30;i++) {
            var retired=handler.getAnimation("move");long revision=model.posePredictionRevision();
            handler.registerAnimation("move",clip(i*16),i);
            assertEquals(-1,retired.currentTick());
            assertTrue(handler.renderAnimations().isEmpty());
            assertEquals(1,model.arm.channelCount());
            assertTrue(model.posePredictionRevision()>revision);
            assertEquals(0,model.arm.applyTransform(Vec.ZERO).x(),1e-12);
            handler.playRepeat("move");
            assertEquals(-4*i,model.arm.applyTransform(Vec.ZERO).x(),1e-12);
        }
    }

    /** The last pose stays for as long as nothing animates the model; the clips it came from do not play on under the next handler. */
    @Test void aNewHandlerStartsWithoutTheClipsOfTheOneBefore() {
        var model=new Model();var handler=new Handler(model);
        for(int i=1;i<=3;i++) {
            handler.registerAnimation("move",clip(i*16),0);handler.playRepeat("move");
            handler.destroy();handler.destroy();
            assertEquals(-4*i,model.arm.applyTransform(Vec.ZERO).x(),1e-12);
            handler=new Handler(model);
            assertEquals(0,model.arm.channelCount());
            assertEquals(0,model.arm.applyTransform(Vec.ZERO).x(),1e-12);
        }
    }

    @Test void invalidEffectsOrLaterChannelsCannotPartiallyReplaceLivePlayback() {
        var model=new Model();var handler=new Handler(model);
        handler.registerAnimation("move",clip(16),0);handler.playRepeat("move");
        var original=handler.getAnimation("move");long revision=model.posePredictionRevision();
        var badEffects=clip(32).getAsJsonObject();
        badEffects.add("effects",JsonParser.parseString("[{\"channel\":\"sound\",\"time\":\"invalid\"}]"));
        assertThrows(NumberFormatException.class,()->handler.registerAnimation("move",badEffects,0));
        var badChannel=clip(32).getAsJsonObject();
        badChannel.getAsJsonObject("bones").getAsJsonObject("arm").add("scale",JsonParser.parseString("{\"invalid\":[1,1,1]}"));
        assertThrows(NumberFormatException.class,()->handler.registerAnimation("move",badChannel,0));
        assertSame(original,handler.getAnimation("move"));
        assertEquals(revision,model.posePredictionRevision());
        assertEquals(1,model.arm.channelCount());
        assertEquals(-4,model.arm.applyTransform(Vec.ZERO).x(),1e-12);
        assertEquals(1,handler.renderAnimations().size());
    }

    @Test void replacingOneShotCancelsOldCompletionAndRestoresInterruptedLoop() throws Exception {
        var model=new Model();var handler=new Handler(model);var callbacks=new AtomicInteger();
        handler.registerAnimation("loop",clip(16),0);handler.registerAnimation("once",clip(32),1);
        handler.playRepeat("loop");handler.playOnce("once",callbacks::incrementAndGet);
        handler.registerAnimation("once",clip(48),1);
        assertEquals(-4,model.arm.applyTransform(Vec.ZERO).x(),1e-12);
        assertEquals("loop",handler.renderAnimations().getFirst().name());
        var tick=AnimationHandlerImpl.class.getDeclaredMethod("tick");tick.setAccessible(true);
        for(int i=0;i<30;i++)tick.invoke(handler);
        assertEquals(0,callbacks.get());
        assertEquals(1,handler.renderAnimations().size());
        handler.playOnce("once",callbacks::incrementAndGet);
        assertEquals(-12,model.arm.applyTransform(Vec.ZERO).x(),1e-12);
    }

    @Test void replacementInvalidatesAndRefitsGpuPoseFromTheNewChannels() {
        var model=new Model();var handler=new Handler(model);
        handler.registerAnimation("move",clip(16),0);handler.playRepeat("move");
        var predictor=new ca.atlasengine.multipart.animationpack.RuntimePosePredictor(model,handler,java.util.List.of("arm"));
        var previous=predictor.state();
        var rig=java.util.List.of(new ca.atlasengine.multipart.animationpack.RuntimePoseWindow.Bone("arm",null,Vec.ZERO,
                java.util.List.of(Vec.ZERO,new Vec(0,32,0))));
        handler.registerAnimation("move",clip(32),0);handler.playRepeat("move");
        assertNotEquals(previous,predictor.state());
        assertEquals(-8,predictor.sample(0).local("arm").translation().x(),1e-12);
        var fit=predictor.fit(rig,100,0,8);
        for(double t=0;t<=fit.window().duration();t+=.25)
            assertEquals(0,predictor.sample(t).worldPoint("arm",new Vec(0,32,0)).distance(
                    fit.window().pose(t).worldPoint("arm",new Vec(0,32,0))),.001);
    }

    @Test void retiredChannelsCannotMoveGeneratedHitboxCellsEvenIfReplayedThroughAnOldReference() {
        net.minestom.server.MinecraftServer.init();
        var model=new Model();
        try {
            var box=model.installHitbox();var handler=new Handler(model);
            handler.registerAnimation("move",clip(16),0);handler.playRepeat("move");
            var retired=handler.getAnimation("move");
            handler.registerAnimation("move",clip(32),0);handler.playRepeat("move");model.draw();
            var cells=box.getChildren().stream().filter(b -> b.getEntity()!=null).toList();
            assertFalse(cells.isEmpty());
            var positions=cells.stream().map(b -> b.getEntity().getPosition()).toList();
            retired.play(false);model.draw();
            for(int i=0;i<cells.size();i++) {
                assertEquals(-8,cells.get(i).applyTransform(Vec.ZERO).x(),1e-12);
                assertEquals(positions.get(i),cells.get(i).getEntity().getPosition(),"Retired clip leaked into a collision cell");
            }
            model.setGlobalScale(2);model.draw();
            for(var cell:box.getChildren())assertEquals(-8,cell.applyTransform(Vec.ZERO).x(),1e-12,
                    "Rebuilt cells must not inherit retired channels");
        } finally {model.destroy();net.minestom.server.MinecraftServer.stopCleanly();}
    }

    @Test void idleHandlerStillAdvancesItsRenderDriverAfterTheLastAnimationStops() throws Exception {
        var model=new Model();var handler=new Handler(model);var draws=new AtomicInteger();
        model.setRenderDriver(new ca.atlasengine.multipart.ModelRenderDriver() {
            public void beforeDraw(){draws.incrementAndGet();}
            public void viewerAdded(net.minestom.server.entity.Player player){}
            public void viewerRemoved(net.minestom.server.entity.Player player){}
            public void close(){}
        });
        handler.registerAnimation("move",clip(16),0);handler.playRepeat("move");handler.stopRepeat("move");
        var tick=AnimationHandlerImpl.class.getDeclaredMethod("tick");tick.setAccessible(true);tick.invoke(handler);
        assertEquals(1,draws.get());
    }
}
