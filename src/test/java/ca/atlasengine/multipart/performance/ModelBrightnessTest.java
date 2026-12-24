package ca.atlasengine.multipart.performance;

import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.entity.Entity;
import net.minestom.server.entity.metadata.display.ItemDisplayMeta;
import net.minestom.server.instance.LightingChunk;
import net.minestom.server.instance.block.Block;
import ca.atlasengine.multipart.GenericModelImpl;
import ca.atlasengine.multipart.ModelEngine;
import ca.atlasengine.multipart.RenderMode;
import ca.atlasengine.multipart.animations.AnimationHandlerImpl;
import ca.atlasengine.multipart.model_bones.display_entity.ModelBonePartDisplay;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** The light on a model, drawn by the CPU and by the GPU. Plays from {@link TestPack}. */
class ModelBrightnessTest {
    private static final int FULL=15<<4|15<<20;

    private static Set<Integer> onBones(TestFixtures.Model model) {
        return model.getParts().stream().filter(p->p instanceof ModelBonePartDisplay && p.getEntity()!=null)
                .map(p->((ItemDisplayMeta)p.getEntity().getEntityMeta()).getBrightnessOverride()).collect(Collectors.toSet());
    }
    private static Object field(Object owner,Class<?> type,String name) throws Exception {
        var field=type.getDeclaredField(name);field.setAccessible(true);return field.get(owner);
    }
    private static Entity carrier(TestFixtures.Model model) throws Exception {
        var renderer=field(model,GenericModelImpl.class,"renderDriver");var display=field(renderer,renderer.getClass(),"display");
        return (Entity)field(display,display.getClass(),"entity");
    }

    @Test void bonesTakeTheBrightnessBeforeAndAfterInit() throws Exception {
        Path out=TestPack.inline();
        MinecraftServer.init();
        try {
            TestFixtures.loadModels(out.resolve("assets"),"model_mappings.json");
            var instance=TestFixtures.loadedInstance();
            var model=new TestFixtures.Model("gem_golem.bbmodel");model.setRenderMode(RenderMode.CPU);
            model.init(instance,new Pos(8,10,8),1);
            assertEquals(Set.of(FULL),onBones(model),"fully lit until somebody changes it");
            model.setBrightness(3,12);
            assertEquals(Set.of(3<<4|12<<20),onBones(model));
            model.useWorldLight();
            assertEquals(Set.of(-1),onBones(model));
            assertThrows(IllegalArgumentException.class,()->model.setBrightness(16,0));
            assertThrows(IllegalArgumentException.class,()->model.setBrightness(0,-1));
            model.destroy();

            var early=new TestFixtures.Model("gem_golem.bbmodel");early.setRenderMode(RenderMode.CPU);
            early.setBrightness(0,15);early.init(instance,new Pos(8,10,8),1);
            assertEquals(Set.of(15<<20),onBones(early));
            early.destroy();
        } finally {MinecraftServer.stopCleanly();}
    }

    @Test void aGpuModelIsLitWhereItStandsAndNotWhereItsDisplayIs() throws Exception {
        Path out=TestPack.inline();
        MinecraftServer.init();
        AnimationHandlerImpl handler=null;
        try {
            TestFixtures.loadModels(out.resolve("assets"),"model_mappings.json");
            ModelEngine.loadRenderPack(out.resolve("render-pack.json"));
            var instance=MinecraftServer.getInstanceManager().createInstanceContainer();
            instance.setChunkSupplier(LightingChunk::new);
            instance.setGenerator(unit->unit.modifier().fillHeight(-64,8,Block.STONE));
            for(int x=-1;x<=1;x++)for(int z=-1;z<=1;z++)instance.loadChunk(x,z).join();
            // A dark room under a roof with a lamp in it, beside the open sky.
            for(int x=0;x<=6;x++)for(int z=0;z<=6;z++)for(int y=8;y<=13;y++)
                if(x==0 || x==6 || z==0 || z==6 || y==13)instance.setBlock(x,y,z,Block.STONE);
            instance.setBlock(3,12,3,Block.GLOWSTONE);

            var model=new TestFixtures.Model("gem_golem.bbmodel");model.setRenderMode(RenderMode.GPU_ONLY);
            model.init(instance,new Pos(11.5,8,11.5),1);
            handler=new AnimationHandlerImpl(model,false);handler.playRepeat("walk");
            var wire=new Wire(instance,"looking");model.addViewer(wire.viewer);
            var meta=(ItemDisplayMeta)carrier(model).getEntityMeta();
            long[] age={1000};var playing=handler;
            Runnable tick=()->{instance.setWorldAge(++age[0]);playing.renderAnimations().forEach(a->a.tick());model.draw();wire.tick();MinecraftServer.getSchedulerManager().processTickEnd();};
            for(int i=0;i<10;i++)tick.run();
            assertEquals(FULL,meta.getBrightnessOverride());
            model.setBrightness(2,9);tick.run();
            assertEquals(2<<4|9<<20,meta.getBrightnessOverride());

            model.useWorldLight();for(int i=0;i<10;i++)tick.run();
            Pos display=carrier(model).getPosition();
            assertEquals(Block.STONE,instance.getBlock(display),"The display should be in the ground, or this tests nothing: "+display);
            assertEquals(15<<20,meta.getBrightnessOverride(),"under the open sky");
            model.setPosition(new Pos(3.5,8,3.5));for(int i=0;i<10;i++)tick.run();
            int light=meta.getBrightnessOverride();
            assertEquals(0,light>>20&15,"no sky under the roof");
            assertTrue((light>>4&15)>=10,"the lamp's light, not "+(light>>4&15));

            model.useWorldLight(6);tick.run();
            assertEquals(light,meta.getBrightnessOverride(),"brighter than the limit already");
            model.setPosition(new Pos(11.5,8,11.5));for(int i=0;i<10;i++)tick.run();
            assertEquals(6<<4|15<<20,meta.getBrightnessOverride(),"the least light from blocks, with the sky's");
            model.useWorldLight();tick.run();
            assertEquals(15<<20,meta.getBrightnessOverride(),"without a limit again");

            // The bones of a model drawn by the CPU, which only have the client's light without a limit.
            var bones=new TestFixtures.Model("gem_golem.bbmodel");bones.setRenderMode(RenderMode.CPU);
            bones.init(instance,new Pos(11.5,8,11.5),1);bones.useWorldLight(6);
            assertEquals(Set.of(6<<4|15<<20),onBones(bones));
            bones.setPosition(new Pos(3.5,8,3.5));
            assertEquals(Set.of(light),onBones(bones),"the lamp's light as soon as it moves there");
            instance.setBlock(3,12,3,Block.AIR);instance.setBlock(3,12,3,Block.STONE);LightingChunk.relight(instance,instance.getChunks());
            bones.draw();
            assertEquals(Set.of(6<<4),onBones(bones),"the limit when the lamp is gone");
            bones.useWorldLight();
            assertEquals(Set.of(-1),onBones(bones));
            assertThrows(IllegalArgumentException.class,()->bones.useWorldLight(16));
            bones.destroy();
            model.destroy();
        } finally {
            if(handler!=null)handler.destroy();
            ModelEngine.clearRenderPack();MinecraftServer.stopCleanly();
        }
    }
}
