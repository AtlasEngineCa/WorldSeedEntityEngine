package ca.atlasengine.multipart.animationpack;
import ca.atlasengine.multipart.performance.TestFixtures;

import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.entity.Entity;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.Player;
import net.minestom.server.network.ConnectionState;
import net.minestom.server.network.packet.server.SendablePacket;
import net.minestom.server.network.packet.server.play.MapDataPacket;
import net.minestom.server.network.player.GameProfile;
import net.minestom.server.network.player.PlayerConnection;
import org.junit.jupiter.api.*;
import java.net.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class RuntimePoseTransportTest {
    @Test void everyWorldHasAllChannelsToItself() {
        var binding=new RuntimePoseTransport.Binding(714,"test:worlds");
        var shared=new RuntimePoseTransport.SharedPool(List.of(715));
        var quarter=new RuntimePoseTransport.Binding(715,"test:worlds-shared",0,false,0,4096);
        for(var pool:List.of(new RuntimePoseTransport.Pool(List.of(binding)),new RuntimePoseTransport.Pool(shared,List.of(quarter),1))) {
            var a=TestFixtures.loadedInstance();var b=TestFixtures.loadedInstance();
            var inA=pool.acquire(a).orElseThrow();
            assertTrue(pool.acquire(a).isEmpty(),"The only channel is in use in this world");
            var inB=pool.acquire(b).orElseThrow();
            var wire=new Wire();var viewer=player(a,wire);
            try {
                inA.addViewer(viewer);
                viewer.setInstance(b,net.minestom.server.coordinate.Pos.ZERO).join();inB.addViewer(viewer);wire.maps.clear();
                var pose=new byte[1152];pose[5]=3;inA.writeSlot(0,pose);
                assertTrue(wire.maps.isEmpty(),"The world a viewer left must not write into the map id the new world uses");
            } finally {viewer.remove();inA.close();inB.close();}
            assertTrue(pool.acquire(a).isPresent());
        }
    }
    @Test void longViewerTravelResynchronizesExistingUploadHelpersOnlyOnce() {
        var instance=TestFixtures.loadedInstance();instance.loadChunk(25,0).join();
        var pool=new RuntimePoseTransport.Pool(List.of(new RuntimePoseTransport.Binding(713,"test:travel")));
        var wire=new Wire();var viewer=player(instance,wire);
        try(var channel=pool.acquire(instance).orElseThrow()) {
            channel.addViewer(viewer);var helpers=frames(viewer);var riders=List.copyOf(viewer.getPassengers());wire.positions.clear();
            viewer.teleport(new Pos(400,0,0)).join();channel.pruneViewers();
            // The two frames and the anchor they ride.
            assertEquals(3,wire.positions.size());assertEquals(helpers,frames(viewer));assertEquals(riders,viewer.getPassengers());
            for(var helper:helpers)assertTrue(wire.positions.stream().anyMatch(p->p.entityId()==helper.getEntityId() && p.position().endPosition().samePoint(helper.getPosition())));
            channel.pruneViewers();assertEquals(3,wire.positions.size(),"Stable viewers need no extra packets");
            viewer.teleport(new Pos(405,0,0)).join();channel.pruneViewers();assertEquals(3,wire.positions.size());
        } finally {viewer.remove();}
    }
    @Test void perViewerBoneGlowSurvivesFullImagesRetirementAndFrozenRecovery() {
        var instance=TestFixtures.loadedInstance();
        var pool=new RuntimePoseTransport.Pool(List.of(new RuntimePoseTransport.Binding(712,"test:glow")));
        byte[] palette=new byte[128];for(int i=0;i<128;i++)palette[i]=(byte)i;
        int bones=256,offset=NativeBoneGlow.offset(bones,16384);int[] colors=new int[bones];Arrays.fill(colors,0x1ff4400);
        byte[] common=NativeBoneGlow.encode(colors,palette);colors[0]=0x10022ff;colors[255]=0;byte[] override=NativeBoneGlow.encode(colors,palette);
        var aWire=new Wire();var a=player(instance,aWire);var bWire=new Wire();var b=player(instance,bWire);
        try(var channel=pool.acquire(instance).orElseThrow()) {
            var frame=new NativeBoneGlow(common,Map.of(a.getUuid(),override),true,Map.of(a.getUuid(),0xffffff));
            channel.setNativeGlow(frame,offset,()->{});channel.addViewer(a);channel.addViewer(b);
            assertGlow(aWire,offset,override);assertGlow(bWire,offset,common);
            channel.setNativeGlow(frame, offset - 128, () -> {});
            assertGlow(aWire, offset - 128, override);
            assertGlow(bWire, offset - 128, common);
            channel.setNativeGlow(frame, offset, () -> {});
            for(int stride:List.of(1152,2048)) {
                byte[] data=new byte[stride];data[32]=9;channel.replaceNativeWindows(List.of(data));
                assertGlow(aWire,offset,override);assertGlow(bWire,offset,common);
                assertThrows(IllegalArgumentException.class,()->channel.writeSlot(offset/stride,data));
            }
            channel.setNativeAppearanceBytes(new byte[RuntimePoseTransport.appearanceBytes(bones)],palette,true,()->{});
            assertGlow(aWire,offset,override);assertGlow(bWire,offset,common);
            int packets=aWire.maps.size();channel.setNativeGlow(frame,offset,()->{});assertEquals(packets,aWire.maps.size());
            colors[0]=0x144ff00;var changed=NativeBoneGlow.encode(colors,palette);
            channel.setNativeGlow(new NativeBoneGlow(changed,Map.of(),true,Map.of()),offset,()->{});
            channel.replaceNativeWindows(List.of(new byte[2048]));assertGlow(bWire,offset,changed);
            channel.removeViewer(a);aWire.maps.clear();channel.addViewer(a);assertGlow(aWire,offset,changed);
        }finally{a.remove();b.remove();}
    }
    private static void assertGlow(Wire wire,int offset,byte[] expected) {
        byte[] image=new byte[16384];
        for(var packet:wire.maps){var patch=packet.colorContent();int width=Byte.toUnsignedInt(patch.columns()),height=Byte.toUnsignedInt(patch.rows());for(int row=0;row<height;row++)System.arraycopy(patch.data(),row*width,image,(Byte.toUnsignedInt(patch.z())+row)*128+Byte.toUnsignedInt(patch.x()),width);}
        assertArrayEquals(expected,Arrays.copyOfRange(image,offset,offset+expected.length));
    }

    @Test void largeAppearanceTailUsesMultipleRowsWithoutOverwritingHistory() {
        var instance=TestFixtures.loadedInstance();
        var pool=new RuntimePoseTransport.Pool(List.of(new RuntimePoseTransport.Binding(711,"test:large")));
        var wire=new Wire();var viewer=player(instance,wire);byte[] palette=new byte[128];for(int i=0;i<128;i++)palette[i]=(byte)i;
        try(var channel=pool.acquire(instance).orElseThrow()) {
            channel.addViewer(viewer);
            for(int count:List.of(128,512,16384)) {
                byte[] flags=new byte[RuntimePoseTransport.appearanceBytes(count)];Arrays.fill(flags,(byte)17);
                int offset=RuntimePoseTransport.appearanceOffset(count,16384);
                channel.setNativeAppearanceBytes(flags,palette,true,()->{});
                assertEquals(16384,wire.maps.getLast().colorContent().data().length);
                flags[flags.length-1]=3;channel.setNativeAppearanceBytes(flags,palette,true,()->{});
                var patch=wire.maps.getLast().colorContent();assertEquals(offset/128,Byte.toUnsignedInt(patch.z()));
                assertEquals(flags.length>128?16384-offset:flags.length,patch.data().length);
                for(int stride:List.of(1152,2048)) {
                    var data=new byte[stride];Arrays.fill(data,(byte)55);int slots=offset/stride;
                    channel.replaceNativeWindows(List.of(data));
                    for(int slot=0;slot<slots;slot++)channel.writeSlot(slot,data);
                    assertThrows(IllegalArgumentException.class,()->channel.writeSlot(slots,data));
                    var lateWire=new Wire();var late=player(instance,lateWire);
                    try {
                        channel.addViewer(late);var image=lateWire.maps.getFirst().colorContent().data();
                        assertEquals(3,image[30]);assertArrayEquals(flags,Arrays.copyOfRange(image,offset,offset+flags.length));
                        assertEquals(55,image[(slots-1)*stride+32]);
                    } finally {channel.removeViewer(late);late.remove();}
                }
            }
        } finally {viewer.remove();}
    }
    @Test void extendedAppearanceSurvivesSlotWrapLayoutChangesAndLateViewers() {
        var instance=TestFixtures.loadedInstance();
        var pool=new RuntimePoseTransport.Pool(List.of(new RuntimePoseTransport.Binding(710,"test:extended")));
        var wire=new Wire();var viewer=player(instance,wire);byte[] palette=new byte[128];for(int i=0;i<128;i++)palette[i]=(byte)i;
        byte[] flags=new byte[19];for(int i=0;i<flags.length;i++)flags[i]=(byte)(i+7);
        try(var channel=pool.acquire(instance).orElseThrow()) {
            channel.addViewer(viewer);channel.setNativeAppearanceBytes(flags,palette,true,()->{});
            assertEquals(16384,wire.maps.getLast().colorContent().data().length,"Marker and distant flags arrive atomically");
            flags[18]=3;channel.setNativeAppearanceBytes(flags,palette,true,()->{});
            assertEquals(19,wire.maps.getLast().colorContent().data().length);
            assertEquals(126,Byte.toUnsignedInt(wire.maps.getLast().colorContent().z()));
            for(int stride:List.of(1152,2048)) {
                var data=new byte[stride];Arrays.fill(data,(byte)55);channel.replaceNativeWindows(List.of(data));
                for(int slot=0;slot<(stride==1152?14:7);slot++)channel.writeSlot(slot,data);
                if(stride==2048)assertThrows(IllegalArgumentException.class,()->channel.writeSlot(7,data));
                var laterWire=new Wire();var later=player(instance,laterWire);
                try {
                    channel.addViewer(later);byte[] image=laterWire.maps.getFirst().colorContent().data();
                    assertEquals(2,image[30]);assertEquals(55,image[32],"Appearance must not overwrite the pose directory");
                    assertArrayEquals(flags,Arrays.copyOfRange(image,16128,16147));
                } finally {channel.removeViewer(later);later.remove();}
            }
        } finally {viewer.remove();}
    }
    @Test void denseSlotsReachLastMapRowsWithoutOverlappingAndRetainFrozenViewers() {
        var instance=TestFixtures.loadedInstance();
        var pool=new RuntimePoseTransport.Pool(List.of(new RuntimePoseTransport.Binding(709,"test:dense")));
        var wire=new Wire();var viewer=player(instance,wire);
        try(var channel=pool.acquire(instance).orElseThrow()) {
            channel.addViewer(viewer);var first=new byte[1152];first[31]=2;
            channel.replaceNativeWindows(List.of(first));
            assertEquals(128,Byte.toUnsignedInt(wire.maps.getLast().colorContent().rows()));
            for(int slot=0;slot<14;slot++){var data=new byte[1152];Arrays.fill(data,(byte)(slot+1));channel.writeSlot(slot,data);}
            var last=wire.maps.getLast().colorContent();assertEquals(117,Byte.toUnsignedInt(last.z()));assertEquals(9,last.rows());
            var changed=new byte[1152];Arrays.fill(changed,(byte)77);channel.writeSlot(13,changed);
            var laterWire=new Wire();var later=player(instance,laterWire);
            try {
                channel.addViewer(later);var image=laterWire.maps.getFirst().colorContent().data();
                for(int slot=0;slot<13;slot++)for(int i=0;i<1152;i++)assertEquals(slot+1,image[slot*1152+i]);
                assertArrayEquals(changed,Arrays.copyOfRange(image,13*1152,14*1152));
            } finally {channel.removeViewer(later);later.remove();}
        } finally {viewer.remove();}
    }
    @BeforeAll static void start(){MinecraftServer.init();}
    @AfterAll static void stop(){MinecraftServer.stopCleanly();}
    static class Wire extends PlayerConnection {
        final List<MapDataPacket> maps=new ArrayList<>();
        final List<net.minestom.server.network.packet.server.play.EntityPositionSyncPacket> positions=new ArrayList<>();
        @Override public void sendPacket(SendablePacket packet){
            var actual=SendablePacket.extractServerPacket(ConnectionState.PLAY,packet);
            if(actual instanceof MapDataPacket map)maps.add(map);
            if(actual instanceof net.minestom.server.network.packet.server.play.EntityPositionSyncPacket position)positions.add(position);
        }
        @Override public SocketAddress getRemoteAddress(){return new InetSocketAddress("127.0.0.1",25565);}
    }
    static Player player(net.minestom.server.instance.Instance instance,Wire wire){
        var player=new Player(wire,new GameProfile(UUID.randomUUID(),"map_test"));
        player.setAutoViewable(false);player.setAutoViewEntities(false);player.setInstance(instance,Pos.ZERO).join();return player;
    }
    /** The map frames riding the player's anchors. */
    static List<Entity> frames(Player player){
        return player.getPassengers().stream().flatMap(anchor->anchor.getPassengers().stream()).toList();
    }
    @Test void leasesIsolateModelsAndClosingPreservesOtherPassengers() {
        var instance=TestFixtures.loadedInstance();
        var pool=new RuntimePoseTransport.Pool(List.of(new RuntimePoseTransport.Binding(701,"test:map0"),new RuntimePoseTransport.Binding(702,"test:map1")));
        var a=pool.acquire(instance).orElseThrow();var b=pool.acquire(instance).orElseThrow();
        assertTrue(pool.acquire(instance).isEmpty());
        var wire=new Wire();var player=player(instance,wire);
        var foreign=new Entity(EntityType.ITEM_DISPLAY);foreign.setInstance(instance,Pos.ZERO).join();player.addPassenger(foreign);
        try {
            a.addViewer(player);b.addViewer(player);a.addViewer(player);
            // Four frames on one anchor, plus the foreign passenger.
            assertEquals(2,player.getPassengers().size());assertEquals(4,frames(player).size());assertEquals(2,wire.maps.size());
            var bytes=new byte[2048];Arrays.fill(bytes,(byte)42);
            assertTrue(a.writeSlot(2,bytes));assertFalse(a.writeSlot(2,bytes));
            assertEquals(3,wire.maps.size());assertEquals(701,wire.maps.getLast().mapId());
            Arrays.fill(bytes,(byte)9);
            assertEquals(42,wire.maps.getLast().colorContent().data()[0],"Caller mutation cannot corrupt queued packets");
            var observerWire=new Wire();var observer=player(instance,observerWire);
            a.addViewer(observer);
            assertEquals(42,observerWire.maps.getFirst().colorContent().data()[4096]);
            a.removeViewer(observer);assertTrue(observer.getPassengers().isEmpty());observer.remove();
            a.close();a.close();assertEquals(2,player.getPassengers().size());assertEquals(2,frames(player).size());assertEquals(1,pool.available(instance));
            assertThrows(IllegalStateException.class,()->a.writeSlot(0,bytes));
            try(var reused=pool.acquire(instance).orElseThrow()) {
                assertEquals(701,reused.binding().mapId());reused.addViewer(player);
                assertTrue(allZero(wire.maps.getLast().colorContent().data()),"Reused channel must reset old pose data");
            }
            b.close();assertEquals(List.of(foreign),player.getPassengers());assertEquals(2,pool.available(instance));
        } finally {a.close();b.close();foreign.remove();player.remove();}
    }
    @Test void framesRideSmallAnchorsSoNoPassengerListGrowsWithTheCrowd() {
        var instance=TestFixtures.loadedInstance();
        var bindings=new ArrayList<RuntimePoseTransport.Binding>();
        for(int i=0;i<40;i++)bindings.add(new RuntimePoseTransport.Binding(900+i,"test:crowd"+i));
        var pool=new RuntimePoseTransport.Pool(bindings);
        var wire=new Wire();var player=player(instance,wire);var channels=new ArrayList<RuntimePoseTransport>();
        try {
            for(int i=0;i<40;i++){var channel=pool.acquire(instance).orElseThrow();channels.add(channel);channel.addViewer(player);}
            assertEquals(80,frames(player).size());
            assertEquals(3,player.getPassengers().size(),"80 frames need three anchors of at most "+MapUploadViewer.PER_ANCHOR);
            for(var anchor:player.getPassengers())assertTrue(anchor.getPassengers().size()<=MapUploadViewer.PER_ANCHOR);
            for(var channel:channels)channel.close();
            assertTrue(player.getPassengers().isEmpty(),"Empty anchors are removed");
        } finally {channels.forEach(RuntimePoseTransport::close);player.remove();}
    }
    /** Every player has two frames for each map in view. Ticked, they took most of the tick with 100 players. */
    @Test void framesAndAnchorsFollowThePlayerWithoutTicking() {
        var instance=TestFixtures.loadedInstance();
        var pool=new RuntimePoseTransport.Pool(List.of(new RuntimePoseTransport.Binding(980,"test:idle")));
        var viewer=player(instance,new Wire());
        try(var channel=pool.acquire(instance).orElseThrow()) {
            channel.addViewer(viewer);var riders=new ArrayList<Entity>(frames(viewer));riders.addAll(viewer.getPassengers());
            assertEquals(3,riders.size());
            for(var rider:riders){long before=rider.getAliveTicks();rider.tick(System.currentTimeMillis());assertEquals(before,rider.getAliveTicks());}
            viewer.teleport(new Pos(9,0,7)).join();
            for(var rider:riders){assertEquals(9,rider.getPosition().x(),0.01);assertEquals(7,rider.getPosition().z(),0.01);}
        } finally {viewer.remove();}
    }
    /** The level of detail goes by this: measured from the player, models right in front of a distant camera lost their small parts. */
    @Test void aPlayerLooksFromTheCameraItWatchesThrough() {
        var instance=TestFixtures.loadedInstance();
        var player=player(instance,new Wire());var camera=new Entity(EntityType.ITEM_DISPLAY);camera.setInstance(instance,new Pos(5,0,5)).join();
        try {
            assertSame(player,MapUploadViewer.carrier(player));
            MapUploadViewer.watchThrough(player,camera);assertSame(camera,MapUploadViewer.carrier(player));
            camera.remove();assertSame(player,MapUploadViewer.carrier(player));
        } finally {MapUploadViewer.watchThrough(player,null);player.remove();}
    }
    @Test void framesReturnToThePlayerWhenTheCameraTheyRideIsRemoved() {
        var instance=TestFixtures.loadedInstance();
        var pool=new RuntimePoseTransport.Pool(List.of(new RuntimePoseTransport.Binding(970,"test:a"),new RuntimePoseTransport.Binding(971,"test:b")));
        var player=player(instance,new Wire());var camera=new Entity(EntityType.ITEM_DISPLAY);camera.setInstance(instance,new Pos(5,0,5)).join();
        try(var first=pool.acquire(instance).orElseThrow();var second=pool.acquire(instance).orElseThrow()) {
            first.addViewer(player);var frames=frames(player);assertEquals(2,frames.size());
            MapUploadViewer.watchThrough(player,camera);assertTrue(player.getPassengers().isEmpty());
            camera.remove(); // Without stopping the spectating first.
            second.addViewer(player);
            assertEquals(4,frames(player).size(),"The frames attached before the camera left must ride the player again");
            assertTrue(frames.stream().noneMatch(Entity::isRemoved));
        } finally {MapUploadViewer.watchThrough(player,null);player.remove();}
    }
    @Test void worldChangesReleaseHelpersAndInvalidWritesDoNotSendPackets() {
        var first=TestFixtures.loadedInstance();
        var second=TestFixtures.loadedInstance();
        var pool=new RuntimePoseTransport.Pool(List.of(new RuntimePoseTransport.Binding(703,"test:map")));
        var wire=new Wire();var viewer=player(first,wire);
        try(var channel=pool.acquire(first).orElseThrow()) {
            channel.addViewer(viewer);var helpers=new ArrayList<Entity>(frames(viewer));helpers.addAll(viewer.getPassengers());
            assertThrows(IllegalArgumentException.class,()->channel.writeSlot(8,new byte[2048]));
            assertThrows(IllegalArgumentException.class,()->channel.writeSlot(0,new byte[12]));assertEquals(1,wire.maps.size());
            viewer.setInstance(second,Pos.ZERO).join();channel.pruneViewers();
            assertTrue(helpers.stream().allMatch(Entity::isRemoved));
            assertThrows(IllegalArgumentException.class,()->channel.addViewer(viewer));
        } finally {viewer.remove();}
    }
    @Test void historyReachesTheLastRowOfTheMap() {
        var instance=TestFixtures.loadedInstance();
        var pool=new RuntimePoseTransport.Pool(List.of(new RuntimePoseTransport.Binding(704,"test:native")));
        var wire=new Wire();var viewer=player(instance,wire);
        try(var channel=pool.acquire(instance).orElseThrow()) {
            channel.addViewer(viewer);var bytes=new byte[2048];Arrays.fill(bytes,(byte)42);
            assertThrows(IllegalArgumentException.class,()->channel.writeSlot(8,bytes));
            assertTrue(channel.writeSlot(7,bytes));assertEquals(16,wire.maps.getLast().colorContent().rows());
            assertEquals(2048,wire.maps.getLast().colorContent().data().length);
            var observerWire=new Wire();var observer=player(instance,observerWire);
            try {channel.addViewer(observer);assertEquals(42,observerWire.maps.getFirst().colorContent().data()[14336]);}
            finally {channel.removeViewer(observer);observer.remove();}
        } finally {viewer.remove();}
    }
    @Test void nativeShortPatchesClearLongTailOnceAndLateJoinReceivesExactWholeImage() {
        var instance=TestFixtures.loadedInstance();
        var pool=new RuntimePoseTransport.Pool(List.of(new RuntimePoseTransport.Binding(705,"test:compact")));
        var wire=new Wire();var viewer=player(instance,wire);
        try(var channel=pool.acquire(instance).orElseThrow()) {
            channel.addViewer(viewer);var old=new byte[2048];Arrays.fill(old,0,1500,(byte)42);
            int count=wire.maps.size();channel.writeSlot(5,old);assertEquals(count+1,wire.maps.size());assertEquals(12,wire.maps.getLast().colorContent().rows());
            var shorter=new byte[2048];Arrays.fill(shorter,0,600,(byte)7);channel.writeSlot(5,shorter);
            assertEquals(12,wire.maps.getLast().colorContent().rows(),"The same packet must clear the previous long tail");
            shorter[500]=9;channel.writeSlot(5,shorter);
            var delta=wire.maps.getLast().colorContent();assertEquals(1,delta.rows());assertEquals(1,delta.columns());
            assertEquals(116,Byte.toUnsignedInt(delta.x()));assertEquals(83,Byte.toUnsignedInt(delta.z()));
            assertArrayEquals(new byte[]{9},delta.data(),"Only the changed pixel is sent; the old tail was already cleared");
            assertFalse(channel.writeSlot(5,shorter));
            var neighbor=new byte[2048];Arrays.fill(neighbor,0,1000,(byte)13);channel.writeSlot(6,neighbor);
            var laterWire=new Wire();var later=player(instance,laterWire);
            try {
                channel.addViewer(later);var image=laterWire.maps.getFirst().colorContent().data();
                assertArrayEquals(shorter,Arrays.copyOfRange(image,5*2048,6*2048));
                assertArrayEquals(neighbor,Arrays.copyOfRange(image,6*2048,7*2048));
            } finally {channel.removeViewer(later);later.remove();}
        } finally {viewer.remove();}
    }
    private static boolean allZero(byte[] bytes){for(byte b:bytes)if(b!=0)return false;return true;}
    @Test void appearancePatchSurvivesSlotWrapAndLateJoinWithoutMutatingHistory() {
        var instance=TestFixtures.loadedInstance();
        var pool=new RuntimePoseTransport.Pool(List.of(new RuntimePoseTransport.Binding(705,"test:appearance")));
        var wire=new Wire();var viewer=player(instance,wire);byte[] palette=new byte[128];
        for(int i=0;i<128;i++)palette[i]=(byte)(i+1);
        try(var channel=pool.acquire(instance).orElseThrow()) {
            channel.addViewer(viewer);int[] begun={0};long flags=3L<<(17*2)|2L;
            channel.setNativeAppearance(flags,palette,()->begun[0]++);
            assertEquals(1,begun[0]);assertEquals(8,wire.maps.getLast().colorContent().data().length);
            int count=wire.maps.size();channel.setNativeAppearance(flags,palette,()->begun[0]++);
            assertEquals(count,wire.maps.size());assertEquals(1,begun[0]);
            byte[] history=new byte[2048];channel.writeSlot(0,history);
            assertTrue(allZero(history),"Appearance must not mutate cached immutable history");
            channel.replaceNativeWindows(List.of(history));
            var observerWire=new Wire();var observer=player(instance,observerWire);
            try {
                channel.addViewer(observer);byte[] pixels=observerWire.maps.getFirst().colorContent().data();long decoded=0;
                for(int i=0;i<6;i++)decoded|=(long)(Byte.toUnsignedInt(pixels[23+i])-1)<<(i*7);
                assertEquals(flags,decoded);
            } finally {channel.removeViewer(observer);observer.remove();}
        } finally {viewer.remove();}
    }
    @Test void sharedMapBandsShareOneViewerUploadAndIsolateWrites() {
        var instance=TestFixtures.loadedInstance();
        int half=RuntimePoseTransport.MAP_BYTES/2;
        var b0=new RuntimePoseTransport.Binding(710,"test:shared0",0,false,0,half);
        var b1=new RuntimePoseTransport.Binding(710,"test:shared1",0,false,half,half);
        var pool=new RuntimePoseTransport.Pool(List.of(b0,b1));
        var wire=new Wire();var viewer=player(instance,wire);
        try(var c0=pool.acquire(instance).orElseThrow();var c1=pool.acquire(instance).orElseThrow()) {
            c0.addViewer(viewer);c1.addViewer(viewer);
            // Two models sharing one map only attach ONE pair of map-upload frames (2 frames, not 4!).
            assertEquals(2,frames(viewer).size(),"Shared map must reuse a single MapUploadViewer");
            var s0=new byte[1152];Arrays.fill(s0,(byte)11);s0[0]=6;s0[1]=18;
            var s1=new byte[1152];Arrays.fill(s1,(byte)22);s1[0]=6;s1[1]=18;
            assertTrue(c0.writeSlot(0,s0));
            assertEquals(0,Byte.toUnsignedInt(wire.maps.getLast().colorContent().z()));
            assertTrue(c1.writeSlot(0,s1));
            assertEquals(64,Byte.toUnsignedInt(wire.maps.getLast().colorContent().z()),"Upper band writes at row 64");
            int before=wire.maps.size();
            var s1b=new byte[1152];Arrays.fill(s1b,(byte)44);c1.writeSlot(1,s1b);
            assertEquals(before+1,wire.maps.size(),"Band 1 sends only its own rows");
            assertEquals(73,Byte.toUnsignedInt(wire.maps.getLast().colorContent().z()));
            // Closing band 1 keeps band 0's shared upload frames alive.
            c1.close();
            assertEquals(2,frames(viewer).size());
            c0.removeViewer(viewer);
            assertTrue(frames(viewer).isEmpty(),"Removing last band closes shared MapUploadViewer");
        } finally {viewer.remove();}
    }
    @Test void fourQuarterBandsShareOneMapWithCompact512ByteSlots() {
        var instance=TestFixtures.loadedInstance();
        int quarter=RuntimePoseTransport.MAP_BYTES/4;
        var bindings=new ArrayList<RuntimePoseTransport.Binding>();
        for(int q=0;q<4;q++)bindings.add(new RuntimePoseTransport.Binding(711,"test:q"+q,0,false,q*quarter,quarter));
        var pool=new RuntimePoseTransport.Pool(bindings);
        var wire=new Wire();var viewer=player(instance,wire);
        var channels=new ArrayList<RuntimePoseTransport>();
        try {
            for(int q=0;q<4;q++){var c=pool.acquire(instance).orElseThrow();channels.add(c);c.addViewer(viewer);}
            assertEquals(2,frames(viewer).size(),"Four models on one shared map still attach only two item frames");
            for(int q=0;q<4;q++) {
                var slot=new byte[512];
                Arrays.fill(slot,(byte)(10+q));
                assertTrue(channels.get(q).writeSlot(4,slot));
                assertEquals(q*32+16,Byte.toUnsignedInt(wire.maps.getLast().colorContent().z()),"Quarter "+q+" slot 4 row");
            }
        } finally {channels.forEach(RuntimePoseTransport::close);viewer.remove();}
    }
    @Test void batchCoalescesAdjacentSlotsAndRootTrackIntoOnePacket() {
        var instance=TestFixtures.loadedInstance();
        var pool=new RuntimePoseTransport.Pool(List.of(new RuntimePoseTransport.Binding(712,"test:batch",0,false,0,4096)));
        var wire=new Wire();var viewer=player(instance,wire);
        try (var channel=pool.acquire(instance).orElseThrow()) {
            channel.addViewer(viewer);
            int before=wire.maps.size();
            var s0=new byte[512];Arrays.fill(s0,(byte)11);
            var s1=new byte[512];Arrays.fill(s1,(byte)12);
            var s2=new byte[512];Arrays.fill(s2,(byte)13);
            var track=new byte[NativePoseStream.ROOT_TRACK_BYTES];Arrays.fill(track,(byte)14);
            channel.beginBatch();
            try {
                channel.writeSlot(0,s0);
                channel.writeSlot(1,s1);
                channel.writeSlot(2,s2);
                channel.setNativeRootTrack(2560,track);
            } finally {channel.endBatch();}
            // Slots 0..2 occupy rows 0..11, rootTrack occupies rows 20..29 -> 2 coalesced packets instead of 4!
            assertEquals(before+2,wire.maps.size(),"Adjacent slots merge into 1 packet and separated rootTrack is 1 packet");
            assertEquals(12,Byte.toUnsignedInt(wire.maps.get(before).colorContent().rows()));
            assertEquals(20,Byte.toUnsignedInt(wire.maps.get(before+1).colorContent().z()));
        } finally {viewer.remove();}
    }
    @Test void crossModelSharedPoolPacksThreeQuarterAndOneQuarterModelsWithLocality() {
        var instance=TestFixtures.loadedInstance();
        var shared=new RuntimePoseTransport.SharedPool(List.of(720,721));
        var largePool=new RuntimePoseTransport.Pool(shared,List.of(
                new RuntimePoseTransport.Binding(720,"test:large0",0,false,0,12288),
                new RuntimePoseTransport.Binding(721,"test:large1",0,false,0,12288)),3);
        var smallPool=new RuntimePoseTransport.Pool(shared,List.of(
                new RuntimePoseTransport.Binding(720,"test:small0",0,false,12288,4096),
                new RuntimePoseTransport.Binding(721,"test:small1",0,false,12288,4096)),1);
        var wire=new Wire();var viewer=player(instance,wire);
        try (var l0=largePool.acquire(instance).orElseThrow();
             var s0=smallPool.acquire(instance).orElseThrow();
             var s1=smallPool.acquire(instance).orElseThrow();
             var l1=largePool.acquire(instance).orElseThrow()) {
            // l0 (3q at q=0) + s0 (1q at q=3) share map 720
            assertEquals(720,l0.binding().mapId());assertEquals(0,l0.binding().bandOffset());assertEquals(12288,l0.binding().bandBytes());
            assertEquals(720,s0.binding().mapId());assertEquals(12288,s0.binding().bandOffset());assertEquals(4096,s0.binding().bandBytes());
            // s1 (1q at q=3) + l1 (3q at q=0) share map 721 (spawn-order locality!)
            assertEquals(721,s1.binding().mapId());assertEquals(12288,s1.binding().bandOffset());
            assertEquals(721,l1.binding().mapId());assertEquals(0,l1.binding().bandOffset());
            l0.addViewer(viewer);s0.addViewer(viewer);s1.addViewer(viewer);l1.addViewer(viewer);
            assertEquals(4,frames(viewer).size(),"4 models across 2 shared maps use only 4 item frames");
        } finally {viewer.remove();}
    }
    @Test void mapResidentStaticGeometryAndMedium768ByteSlotsSurviveDynamicWrites() {
        var instance=TestFixtures.loadedInstance();
        int bandBytes=6144;
        int staticOffset=bandBytes;
        int staticLen=RuntimePoseTransport.MAP_BYTES-staticOffset;
        var pool=new RuntimePoseTransport.Pool(List.of(new RuntimePoseTransport.Binding(722,"test:mapres",0,false,0,bandBytes)));
        var wire=new Wire();var viewer=player(instance,wire);
        try (var channel=pool.acquire(instance).orElseThrow()) {
            byte[] staticGeom=new byte[staticLen];
            for(int i=0;i<staticLen;i++)staticGeom[i]=(byte)(100+(i%50));
            channel.setNativeStaticGeometry(staticOffset,staticGeom,List.of());

            byte[] slot0=new byte[768];
            Arrays.fill(slot0,(byte)22);
            assertTrue(channel.writeSlot(0,slot0));
            byte[] track=new byte[NativePoseStream.ROOT_TRACK_BYTES];
            Arrays.fill(track,(byte)33);
            channel.setNativeRootTrack(4608,track);

            // First viewer receives the full 128x128 map containing both dynamic band and static tail.
            channel.addViewer(viewer);
            var full=wire.maps.getLast().colorContent().data();
            assertEquals(RuntimePoseTransport.MAP_BYTES,full.length);
            assertEquals((byte)22,full[0]);
            assertEquals((byte)33,full[4608]);
            for(int i=0;i<staticLen;i++)assertEquals(staticGeom[i],full[staticOffset+i],"Static tail byte "+i);

            // Subsequent dynamic replaceWindows must never clobber [staticOffset..16383].
            byte[] slot1=new byte[768];
            Arrays.fill(slot1,(byte)44);
            assertTrue(channel.replaceNativeWindows(List.of(slot0,slot1)));
            var lateWire=new Wire();var lateViewer=player(instance,lateWire);
            try {
                channel.addViewer(lateViewer);
                var lateFull=lateWire.maps.getLast().colorContent().data();
                assertEquals((byte)44,lateFull[768]);
                for(int i=0;i<staticLen;i++)assertEquals(staticGeom[i],lateFull[staticOffset+i],"Late viewer static tail byte "+i);
            } finally {lateViewer.remove();}
        } finally {viewer.remove();}
    }
    @Test void multiMapZeroDownscaleMirrorsDynamicBandAndPreservesDistinctStaticTails() {
        var instance=TestFixtures.loadedInstance();
        int bandBytes=6144;
        int staticOffset=bandBytes;
        int staticLen=RuntimePoseTransport.MAP_BYTES-staticOffset;
        var binding=new RuntimePoseTransport.Binding(730,"test:multimap",0,false,0,bandBytes,-1,List.of(731,732));
        var pool=new RuntimePoseTransport.Pool(List.of(binding));
        var wire=new Wire();var viewer=player(instance,wire);
        try (var channel=pool.acquire(instance).orElseThrow()) {
            byte[] primaryStatic=new byte[staticLen];
            byte[] extraStatic1=new byte[staticLen];
            byte[] extraStatic2=new byte[staticLen];
            Arrays.fill(primaryStatic,(byte)101);
            Arrays.fill(extraStatic1,(byte)102);
            Arrays.fill(extraStatic2,(byte)103);
            channel.setNativeStaticGeometry(staticOffset,primaryStatic,List.of(extraStatic1,extraStatic2));

            channel.addViewer(viewer);
            // 3 distinct maps -> 6 item frames (2 per map) and 3 full-image map packets on join.
            assertEquals(6,frames(viewer).size());
            assertEquals(3,wire.maps.size());
            Map<Integer,byte[]> initialImages=new HashMap<>();
            for(var pkt:wire.maps)initialImages.put(pkt.mapId(),pkt.colorContent().data());
            assertEquals((byte)101,initialImages.get(730)[staticOffset]);
            assertEquals((byte)102,initialImages.get(731)[staticOffset]);
            assertEquals((byte)103,initialImages.get(732)[staticOffset]);

            // Dynamic slot + root track writes must mirror across all 3 map IDs without touching static tails.
            wire.maps.clear();
            byte[] slot0=new byte[768];
            Arrays.fill(slot0,(byte)55);
            assertTrue(channel.writeSlot(0,slot0));
            assertEquals(3,wire.maps.size());
            assertEquals(Set.of(730,731,732),wire.maps.stream().map(MapDataPacket::mapId).collect(java.util.stream.Collectors.toSet()));

            wire.maps.clear();
            byte[] track=new byte[NativePoseStream.ROOT_TRACK_BYTES];
            Arrays.fill(track,(byte)66);
            channel.setNativeRootTrack(4608,track);
            assertEquals(3,wire.maps.size());

            // Late viewer gets mirrored dynamic band + each map's own static tail.
            var lateWire=new Wire();var lateViewer=player(instance,lateWire);
            try {
                channel.addViewer(lateViewer);
                assertEquals(3,lateWire.maps.size());
                Map<Integer,byte[]> lateImages=new HashMap<>();
                for(var pkt:lateWire.maps)lateImages.put(pkt.mapId(),pkt.colorContent().data());
                for(int id:new int[]{730,731,732}) {
                    assertEquals((byte)55,lateImages.get(id)[0],"Mirrored slot 0 on map "+id);
                    assertEquals((byte)66,lateImages.get(id)[4608],"Mirrored root track on map "+id);
                }
                assertEquals((byte)101,lateImages.get(730)[staticOffset+10]);
                assertEquals((byte)102,lateImages.get(731)[staticOffset+10]);
                assertEquals((byte)103,lateImages.get(732)[staticOffset+10]);
            } finally {channel.removeViewer(lateViewer);lateViewer.remove();}
            channel.removeViewer(viewer);
            assertTrue(frames(viewer).isEmpty(),"Removing viewer releases upload frames for all extra maps");
        } finally {viewer.remove();}
    }
    @Test void halfMapStaticGeometryAndWide1408ByteSlotsStayIsolatedAcrossHalves() {
        var instance=TestFixtures.loadedInstance();
        int bandBytes=4480;
        int halfBytes=RuntimePoseTransport.MAP_BYTES/2;
        int staticLen=halfBytes-bandBytes;
        var b0=new RuntimePoseTransport.Binding(735,"test:half0",0,false,0,bandBytes);
        var b1=new RuntimePoseTransport.Binding(735,"test:half1",0,false,halfBytes,bandBytes);
        var pool=new RuntimePoseTransport.Pool(List.of(b0,b1));
        var wire=new Wire();var viewer=player(instance,wire);
        try (var c0=pool.acquire(instance).orElseThrow();var c1=pool.acquire(instance).orElseThrow()) {
            byte[] s0=new byte[staticLen];Arrays.fill(s0,(byte)111);
            byte[] s1=new byte[staticLen];Arrays.fill(s1,(byte)122);
            c0.setNativeStaticGeometry(bandBytes,s0,List.of());
            c0.addViewer(viewer);
            // Seed and attach second half AFTER first half is already viewed (tests shared-map incremental patch!).
            c1.setNativeStaticGeometry(bandBytes,s1,List.of());
            c1.addViewer(viewer);
            assertEquals(2,frames(viewer).size(),"Two half-map models on one map share a single MapUploadViewer");
            byte[] full=new byte[RuntimePoseTransport.MAP_BYTES];
            for(var pkt:wire.maps){
                var p=pkt.colorContent();int w=Byte.toUnsignedInt(p.columns()),h=Byte.toUnsignedInt(p.rows());
                for(int r=0;r<h;r++)System.arraycopy(p.data(),r*w,full,(Byte.toUnsignedInt(p.z())+r)*128+Byte.toUnsignedInt(p.x()),w);
            }
            assertEquals((byte)111,full[bandBytes]);
            assertEquals((byte)111,full[halfBytes-1]);
            assertEquals((byte)122,full[halfBytes+bandBytes]);
            assertEquals((byte)122,full[RuntimePoseTransport.MAP_BYTES-1]);
        } finally {viewer.remove();}

        // Verify 1408-byte WIDE_SLOT_BYTES dense stride works cleanly on a 104-bone rig band.
        int wideBand=8960;
        var widePool=new RuntimePoseTransport.Pool(List.of(new RuntimePoseTransport.Binding(736,"test:wide",0,false,0,wideBand)));
        var wideWire=new Wire();var wideViewer=player(instance,wideWire);
        try (var cw=widePool.acquire(instance).orElseThrow()) {
            cw.addViewer(wideViewer);
            byte[] w0=new byte[1408];Arrays.fill(w0,(byte)42);
            assertTrue(cw.writeSlot(0,w0));
            assertTrue(cw.writeSlot(4,w0));
        } finally {wideViewer.remove();}
    }
}
