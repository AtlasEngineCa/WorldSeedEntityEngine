package ca.atlasengine.multipart.performance;

import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.entity.Entity;
import net.minestom.server.event.player.PlayerPacketOutEvent;
import net.minestom.server.network.packet.server.play.EntityMetaDataPacket;
import ca.atlasengine.multipart.GenericModelImpl;
import ca.atlasengine.multipart.GpuSettings;
import ca.atlasengine.multipart.ModelEngine;
import ca.atlasengine.multipart.RenderMode;
import ca.atlasengine.multipart.animationpack.VanillaDisplayClock;
import ca.atlasengine.multipart.animations.AnimationHandlerImpl;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A player arrives at a crowd nobody was watching, so every model starts in one tick. Only as many
 * may start and be fitted as a tick has time for; what the others send must cost no measuring at all.
 * Plays from {@link TestPack}.
 */
class CrowdStartTest {
    private static final int MODELS=150;
    private static final String PACK="ca.atlasengine.multipart.animationpack.";
    private static Object field(Object owner,Class<?> type,String name) throws Exception {
        Field field=type.getDeclaredField(name);field.setAccessible(true);return field.get(owner);
    }
    private static Object call(Object owner,String name) throws Exception {
        var method=owner.getClass().getDeclaredMethod(name);method.setAccessible(true);return method.invoke(owner);
    }
    private static long measured() throws Exception {
        return ((LongAdder)field(null,Class.forName(PACK+"RuntimePoseWindow"),"MEASURED")).sum();
    }
    /** Time charged to this tick's fit budget. */
    private static long spent() throws Exception {
        var spent=Class.forName(PACK+"RuntimePosePredictor").getDeclaredMethod("spentThisTick");spent.setAccessible(true);
        return (long)spent.invoke(null);
    }
    /** Models the player can see: the others wait for a tick with time to start them. */
    private static int started(List<Object> streamers) throws Exception {
        int started=0;for(var streamer:streamers)if(((Collection<?>)field(streamer,streamer.getClass(),"waiting")).isEmpty())started++;
        return started;
    }
    @Test void aCrowdStartingInOneTickStaysInsideTheFitBudget() throws Exception {
        Path out=TestPack.inline();
        long budget=GpuSettings.getFitBudgetMicros();
        MinecraftServer.init();
        var models=new ArrayList<TestFixtures.Model>();var handlers=new ArrayList<AnimationHandlerImpl>();
        try {
            TestFixtures.loadModels(out.resolve("assets"),"model_mappings.json");
            ModelEngine.loadRenderPack(out.resolve("render-pack.json"));
            var instance=TestFixtures.loadedInstance();
            var streamers=new ArrayList<Object>();var carriers=new ArrayList<Integer>();
            for(int i=0;i<MODELS;i++) {
                var model=new TestFixtures.Model("gem_golem.bbmodel");model.setRenderMode(RenderMode.GPU_ONLY);
                model.init(instance,new Pos(i%15,0,i/15),1);
                var handler=new AnimationHandlerImpl(model,false);handler.playRepeat("walk");
                // Every model in another phase and pose: none is served by another one's curve.
                for(int t=0;t<i%40;t++){instance.setWorldAge(instance.getWorldAge()+1);handler.renderAnimations().forEach(a->a.tick());model.draw();}
                models.add(model);handlers.add(handler);
                var renderer=field(model,GenericModelImpl.class,"renderDriver");streamers.add(field(renderer,renderer.getClass(),"stream"));
                var display=field(renderer,renderer.getClass(),"display");
                carriers.add(((Entity)call(display,"entity")).getEntityId());
                // 50 ms a tick, however long they take here: a display stretches its clock on a slow server.
                var nanos=display.getClass().getDeclaredField("nanos");nanos.setAccessible(true);
                nanos.set(display,(java.util.function.LongSupplier)()->instance.getWorldAge()*50_000_000L);
            }
            GpuSettings.setFitBudgetMicros(1); // Room for one fit per tick: it is used up once anything was fitted.
            var clocks=new HashMap<Integer,VanillaDisplayClock>();
            MinecraftServer.getGlobalEventHandler().addListener(PlayerPacketOutEvent.class,event->{
                if(event.getPacket() instanceof EntityMetaDataPacket meta && carriers.contains(meta.entityId()))
                    clocks.computeIfAbsent(meta.entityId(),id->new VanillaDisplayClock()).receive(meta);
            });
            // The budget is counted by one world's ticks, and the world of the test before this one keeps it for 250 ms.
            Thread.sleep(300);instance.setWorldAge(10_000);models.getFirst().draw();
            var wire=new Wire(instance,"arriving");
            long before=measured();
            for(var model:models)model.addViewer(wire.viewer);
            assertEquals(before,measured(),"Starting a model measured a curve");
            assertEquals(1,started(streamers),"Models started in the tick the player arrived, with room for one");
            int waited=0;int[] startedAt=new int[MODELS];
            for(int tick=1;tick<=MODELS+20;tick++) {
                instance.setWorldAge(10_000+tick);int fitted=0,running=started(streamers);
                for(int i=0;i<MODELS;i++) {
                    handlers.get(i).renderAnimations().forEach(a->a.tick());
                    long paid=fitted==0?0:spent(),work=measured();models.get(i).draw();
                    if(spent()>paid)fitted++;
                    else {waited++;assertEquals(work,measured(),"Model "+i+" measured a curve outside the budget in tick "+tick);}
                    assertEquals(0,(int)field(streamers.get(i),streamers.get(i).getClass(),"heldTicks"),"Model "+i+" stood still in tick "+tick);
                }
                assertEquals(Math.min(MODELS,running+1),started(streamers),"One more model starts every tick, whatever fits cost");
                assertTrue(fitted<=1,fitted+" models fitted curves in tick "+tick+" with room for one");
                wire.tick();MinecraftServer.getSchedulerManager().processTickEnd();
                clocks.values().forEach(VanillaDisplayClock::tick);
                for(int i=0;i<MODELS;i++) {
                    boolean shown=wire.spawned.contains(carriers.get(i));
                    assertEquals(started(List.of(streamers.get(i)))==1,shown,"Model "+i+" is shown when it was started, tick "+tick);
                    if(!shown)continue;
                    if(startedAt[i]==0)startedAt[i]=tick;
                    int sequence=(int)call(field(streamers.get(i),streamers.get(i).getClass(),"nativeStream"),"sequence");
                    double at=clocks.get(carriers.get(i)).draw(.5,sequence);
                    assertTrue(at<=sequence+1e-3 && at>=sequence-(tick-startedAt[i]<10?6:3.5),"Model "+i+" draws "+at+" of "+sequence+" in tick "+tick);
                }
            }
            assertTrue(waited>MODELS,"The crowd never had to wait, so this tested nothing");
        } finally {
            GpuSettings.setFitBudgetMicros(budget);
            handlers.forEach(AnimationHandlerImpl::destroy);models.forEach(TestFixtures.Model::destroy);
            ModelEngine.clearRenderPack();MinecraftServer.stopCleanly();
        }
    }
}
