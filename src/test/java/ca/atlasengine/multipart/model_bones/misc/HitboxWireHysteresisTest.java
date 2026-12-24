package ca.atlasengine.multipart.model_bones.misc;

import com.google.gson.JsonParser;
import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.Player;
import net.minestom.server.network.ConnectionState;
import net.minestom.server.network.packet.server.SendablePacket;
import net.minestom.server.network.packet.server.ServerPacket;
import net.minestom.server.network.packet.server.play.EntityMetaDataPacket;
import net.minestom.server.network.player.GameProfile;
import net.minestom.server.network.player.PlayerConnection;
import ca.atlasengine.multipart.GenericModelImpl;
import ca.atlasengine.multipart.model_bones.ModelBone;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class HitboxWireHysteresisTest {
    private static final class Model extends GenericModelImpl {
        @Override public String getId(){return "hitbox_wire_hysteresis_test";}
        @Override public Point getOffset(String name){return Vec.ZERO;}
        @Override public Point getDiff(String name){return null;}
        void install(ModelBoneHitbox hitbox){instance=MinecraftServer.getInstanceManager().createInstanceContainer();parts.put(hitbox.getName(),hitbox);}
    }

    private static final class PacketCounter extends PlayerConnection {
        final List<ServerPacket> packets=new ArrayList<>();
        @Override public void sendPacket(SendablePacket packet) {
            ServerPacket actual=SendablePacket.extractServerPacket(ConnectionState.PLAY,packet);
            if(actual!=null)packets.add(actual);
        }
        @Override public SocketAddress getRemoteAddress(){return new InetSocketAddress("127.0.0.1",25565);}
        long hitboxMetadata(Set<Integer> ids){
            return packets.stream().filter(EntityMetaDataPacket.class::isInstance).map(EntityMetaDataPacket.class::cast)
                    .filter(packet->ids.contains(packet.entityId())).count();
        }
        void reset(){packets.clear();}
    }

    @Test void exactCollisionBoundsAndBoundedWireHysteresisAvoidMetadataForSmallSizeOscillation() {
        MinecraftServer.init();
        try {
            var model=new Model();model.setPosition(Pos.ZERO);
            var cubes=JsonParser.parseString("[{\"origin\":[0,0,0],\"size\":[4,4,4]}]").getAsJsonArray();
            var hitbox=new ModelBoneHitbox(Vec.ZERO,"hitbox",Vec.ZERO,model,Vec.ZERO,0,0,cubes,true,1);
            model.install(hitbox);
            var instance=model.getInstance();for(int x=-1;x<=1;x++)for(int z=-1;z<=1;z++)instance.loadChunk(x,z).join();
            hitbox.spawn(instance,Pos.ZERO).join();model.setGlobalScale(.7f);model.draw();

            var counter=new PacketCounter();var viewer=new Player(counter,new GameProfile(UUID.randomUUID(),"hitboxwire"));
            viewer.setAutoViewEntities(false);viewer.setAutoViewable(false);viewer.setInstance(instance,Pos.ZERO).join();
            model.addViewer(viewer);
            Set<Integer> ids=new HashSet<>();
            for(ModelBone child:hitbox.getChildren())ids.add(child.getEntity().getEntityId());
            assertFalse(ids.isEmpty());
            counter.reset();

            // These full AABB sizes move in both dimensions, but stay inside the prior wire envelope.
            for(float scale:new float[]{.702f,.698f,.701f,.699f,.702f,.698f}) {
                model.setGlobalScale(scale);model.draw();
                for(ModelBone child:hitbox.getChildren()) {
                    var exact=child.getEntity().getBoundingBox();
                    assertEquals(scale,exact.width(),1e-5,"server collision width remains exact");
                    assertEquals(scale,exact.depth(),1e-5,"server collision depth remains exact");
                    assertEquals(scale,exact.height(),1e-5,"server collision height remains exact");
                    var meta=(net.minestom.server.entity.metadata.other.InteractionMeta)child.getEntity().getEntityMeta();
                    assertEquals(Math.rint(meta.getWidth()*64),meta.getWidth()*64,1e-5,"wire width follows the 1/64 grid");
                    assertEquals(Math.rint(meta.getHeight()*64),meta.getHeight()*64,1e-5,"wire height follows the 1/64 grid");
                    assertTrue(meta.getWidth()>=Math.max(exact.width(),exact.depth()));
                    assertTrue(meta.getWidth()-Math.max(exact.width(),exact.depth())<=1d/32);
                    assertTrue(meta.getHeight()>=exact.height());
                    assertTrue(meta.getHeight()-exact.height()<=1d/32);
                }
            }
            assertEquals(0,counter.hitboxMetadata(ids),"bounded dimension oscillation must not dirty interaction metadata");

            model.setGlobalScale(.72f);model.draw();
            assertTrue(counter.hitboxMetadata(ids)>0,"growth outside the retained envelope expands metadata immediately");
            for(ModelBone child:hitbox.getChildren()) {
                var exact=child.getEntity().getBoundingBox();
                assertTrue(child.getEntity().getEntityMeta() instanceof net.minestom.server.entity.metadata.other.InteractionMeta);
                var meta=(net.minestom.server.entity.metadata.other.InteractionMeta)child.getEntity().getEntityMeta();
                assertEquals(Math.rint(meta.getWidth()*64),meta.getWidth()*64,1e-5);
                assertEquals(Math.rint(meta.getHeight()*64),meta.getHeight()*64,1e-5);
                assertTrue(meta.getWidth()>=Math.max(exact.width(),exact.depth()));
                assertTrue(meta.getWidth()-Math.max(exact.width(),exact.depth())<=1d/32);
                assertTrue(meta.getHeight()>=exact.height());assertTrue(meta.getHeight()-exact.height()<=1d/32);
            }

            counter.reset();model.setGlobalScale(.7f);model.draw();
            assertTrue(counter.hitboxMetadata(ids)>0,"shrink beyond the overshoot cap reduces metadata promptly");
            for(ModelBone child:hitbox.getChildren()) {
                var exact=child.getEntity().getBoundingBox();var meta=(net.minestom.server.entity.metadata.other.InteractionMeta)child.getEntity().getEntityMeta();
                assertEquals(Math.rint(meta.getWidth()*64),meta.getWidth()*64,1e-5);
                assertEquals(Math.rint(meta.getHeight()*64),meta.getHeight()*64,1e-5);
                assertTrue(meta.getWidth()>=Math.max(exact.width(),exact.depth()));
                assertTrue(meta.getWidth()-Math.max(exact.width(),exact.depth())<=1d/32);
                assertTrue(meta.getHeight()>=exact.height());assertTrue(meta.getHeight()-exact.height()<=1d/32);
            }
            model.destroy();viewer.remove();
        } finally {MinecraftServer.stopCleanly();}
    }
}
