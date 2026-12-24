package ca.atlasengine.multipart.performance;

import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.event.player.PlayerPacketOutEvent;
import net.minestom.server.network.packet.server.play.EntityMetaDataPacket;
import ca.atlasengine.multipart.GenericModelImpl;
import ca.atlasengine.multipart.ModelEngine;
import ca.atlasengine.multipart.RenderMode;
import ca.atlasengine.multipart.animationpack.GpuModelRenderer;
import ca.atlasengine.multipart.animationpack.VanillaDisplayClock;
import ca.atlasengine.multipart.animations.AnimationHandlerImpl;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A real stream through animations, pauses, a move, a restart and a second viewer: no client's clock
 * may pass the last committed tick, or stay more than the playback buffer behind it.
 * Plays from {@link TestPack}.
 */
class CarrierClockPlaybackTest {
    private static Object field(Object owner,String name) throws Exception {
        var field=owner.getClass().getDeclaredField(name);field.setAccessible(true);return field.get(owner);
    }
    @Test void theClockStaysInsideTheStream() throws Exception {
        Path out=TestPack.inline();
        MinecraftServer.init();
        TestFixtures.Model model=null;AnimationHandlerImpl handler=null;
        try {
            TestFixtures.loadModels(out.resolve("assets"),"model_mappings.json");
            ModelEngine.loadRenderPack(out.resolve("render-pack.json"));
            var instance=TestFixtures.loadedInstance();
            model=new TestFixtures.Model("gem_golem.bbmodel");model.setRenderMode(RenderMode.GPU_ONLY);model.init(instance,Pos.ZERO,2);
            handler=new AnimationHandlerImpl(model,false);
            var driver=GenericModelImpl.class.getDeclaredField("renderDriver");driver.setAccessible(true);
            var renderer=(GpuModelRenderer)driver.get(model);
            int carrier=((net.minestom.server.entity.Entity)call(field(renderer,"display"),"entity")).getEntityId();
            var clocks=new HashMap<UUID,VanillaDisplayClock>();int[] targets={0};
            MinecraftServer.getGlobalEventHandler().addListener(PlayerPacketOutEvent.class,event->{
                if(event.getPacket() instanceof EntityMetaDataPacket meta && meta.entityId()==carrier) {
                    clocks.computeIfAbsent(event.getPlayer().getUuid(),id->new VanillaDisplayClock()).receive(meta);
                    if(event.getPlayer().getUsername().equals("first"))targets[0]++;
                }
            });
            var first=new Wire(instance,"first");var second=new Wire(instance,"second");
            model.addViewer(first.viewer);
            int committed=0,last=-1,settled=0;boolean restarted=false;
            for(int i=0;i<700;i++) {
                if(i%90==5)handler.playRepeat("walk");
                if(i%90==60)handler.stopRepeat("walk");
                if(i>200 && i<330)model.setPosition(new Pos(0,0,(i-200)*.2));
                if(i==243)model.addViewer(second.viewer);
                if(i==470)model.setGlobalScale(.001f);
                if(i==480)model.setGlobalScale(2);
                instance.setWorldAge(i+1);
                handler.renderAnimations().forEach(a->a.tick());
                model.draw();first.tick();second.tick();
                MinecraftServer.getSchedulerManager().processTickEnd();
                var stream=field(renderer,"stream");int sequence=(int)call(field(stream,"nativeStream"),"sequence");
                if(sequence<last)restarted=true;
                if(sequence==last+1){committed++;settled++;}else settled=0;
                last=sequence;
                for(var entry:clocks.entrySet()) {
                    var clock=entry.getValue();clock.tick();
                    boolean joining=!first.viewer.getUuid().equals(entry.getKey()) && i<255;
                    for(double partial:new double[]{.1,.5,.9}) {
                        double at=clock.draw(partial,sequence);
                        assertTrue(at<=sequence+1e-3,"tick "+i+": clock "+at+" passed "+sequence);
                        if(!joining && settled>20)assertTrue(at>=sequence-3.5,"tick "+i+": clock "+at+" is far behind "+sequence);
                    }
                }
            }
            assertTrue(committed>300 && clocks.size()==2);
            assertTrue(restarted,"A model that was scaled away starts its stream again");
            assertTrue(targets[0]<committed*.6,targets[0]+" carrier updates for "+committed+" ticks");
        } finally {
            if(handler!=null)handler.destroy();if(model!=null)model.destroy();
            ModelEngine.clearRenderPack();MinecraftServer.stopCleanly();
        }
    }
    private static Object call(Object owner,String name) throws Exception {
        var method=owner.getClass().getDeclaredMethod(name);method.setAccessible(true);return method.invoke(owner);
    }
}
