package ca.atlasengine.multipart.animationpack;
import ca.atlasengine.multipart.performance.TestFixtures;

import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.entity.Player;
import net.minestom.server.event.player.*;
import net.minestom.server.event.server.ServerTickMonitorEvent;
import net.minestom.server.monitoring.TickMonitor;
import net.minestom.server.network.ConnectionState;
import net.minestom.server.network.packet.client.common.ClientPongPacket;
import net.minestom.server.network.packet.server.*;
import net.minestom.server.network.packet.server.common.PingPacket;
import net.minestom.server.network.packet.server.play.*;
import net.minestom.server.network.player.*;
import org.junit.jupiter.api.*;
import java.net.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class NativeHistoryBatchTest {
    @BeforeAll static void init(){MinecraftServer.init();}
    @AfterAll static void stop(){MinecraftServer.stopCleanly();}
    static class Wire extends PlayerConnection {
        final List<ServerPacket> packets=new ArrayList<>();
        @Override public void sendPacket(SendablePacket packet){packets.add(SendablePacket.extractServerPacket(ConnectionState.PLAY,packet));}
        @Override public SocketAddress getRemoteAddress(){return new InetSocketAddress("127.0.0.1",25565);}
        List<PingPacket> pings(){return packets.stream().filter(PingPacket.class::isInstance).map(PingPacket.class::cast).toList();}
    }
    static Player player(Wire wire) {
        var instance=TestFixtures.loadedInstance();
        var player=new Player(wire,new GameProfile(UUID.randomUUID(),"history_batch"));player.setAutoViewEntities(false);player.setAutoViewable(false);
        player.setInstance(instance,Pos.ZERO).join();wire.packets.clear();return player;
    }
    static void monitor(){MinecraftServer.getGlobalEventHandler().call(new ServerTickMonitorEvent(new TickMonitor(0,0)));}
    static void pong(Player player,int id){MinecraftServer.getGlobalEventHandler().call(new PlayerPacketEvent(player,new ClientPongPacket(id)));}
    static void tick(Player player){MinecraftServer.getGlobalEventHandler().call(new PlayerTickEndEvent(player));}
    static void metadata(Player player,int entity) {
        player.sendPacket(new BundlePacket());player.sendPacket(new EntityMetaDataPacket(entity,Map.of()));player.sendPacket(new BundlePacket());
    }
    @Test void twoModelHistoryWaitersShareOneOrderedPingAndStillWaitTwoSubsequentTicks() {
        var wire=new Wire();var player=player(wire);
        metadata(player,11);var first=new ClientDisplayBarrier(List.of(player),2);
        metadata(player,22);var second=new ClientDisplayBarrier(List.of(player),2);
        try {
            assertEquals(0,wire.pings().size(),"No certificate may precede the end-of-send monitor");tick(player);tick(player);
            assertFalse(first.ready(List.of(player)));assertFalse(second.ready(List.of(player)));
            monitor();assertEquals(1,wire.pings().size(),"Two models use one viewer certificate");
            assertInstanceOf(PingPacket.class,wire.packets.getLast());
            assertEquals(2,wire.packets.stream().filter(EntityMetaDataPacket.class::isInstance).count());
            assertEquals(4,wire.packets.stream().filter(BundlePacket.class::isInstance).count());
            pong(player,wire.pings().getFirst().id());tick(player);
            assertFalse(first.ready(List.of(player)));assertFalse(second.ready(List.of(player)));
            tick(player);assertTrue(first.ready(List.of(player)));assertTrue(second.ready(List.of(player)));
            monitor();assertEquals(1,wire.pings().size(),"Idle monitor events add no ping");
        } finally {first.close();second.close();player.remove();}
    }
    @Test void cancellingOneModelBeforeOrAfterFlushDoesNotCancelAnotherModelsCertificate() {
        var wire=new Wire();var player=player(wire);
        var first=new ClientDisplayBarrier(List.of(player),2);var second=new ClientDisplayBarrier(List.of(player),2);
        first.close();monitor();assertEquals(1,wire.pings().size());
        try {
            pong(player,wire.pings().getLast().id());tick(player);tick(player);assertTrue(second.ready(List.of(player)));assertFalse(first.ready(List.of(player)));
            var a=new ClientDisplayBarrier(List.of(player),2);var b=new ClientDisplayBarrier(List.of(player),2);monitor();a.close();
            try {pong(player,wire.pings().getLast().id());tick(player);tick(player);assertTrue(b.ready(List.of(player)));}
            finally {a.close();b.close();}
            var abandoned=new ClientDisplayBarrier(List.of(player),2);abandoned.close();int count=wire.pings().size();monitor();assertEquals(count,wire.pings().size());
        } finally {first.close();second.close();player.remove();}
    }
    @Test void transitionsShareTheTickPingAndLaterBarriersNeverJoinAnAlreadySentPing() {
        var wire=new Wire();var player=player(wire);var history=new ClientDisplayBarrier(List.of(player),2);
        var transition=new ClientDisplayBarrier(List.of(player),0);
        try {
            assertEquals(0,wire.pings().size(),"Barriers wait for the end of the tick");
            monitor();assertEquals(1,wire.pings().size(),"One ping per player per tick");
            int first=wire.pings().getFirst().id();
            var later=new ClientDisplayBarrier(List.of(player),2);var laterTransition=new ClientDisplayBarrier(List.of(player),0);
            try {
                pong(player,first);assertTrue(transition.ready(List.of(player)));
                tick(player);tick(player);assertTrue(history.ready(List.of(player)));
                assertFalse(later.ready(List.of(player)));assertFalse(laterTransition.ready(List.of(player)));
                monitor();assertEquals(2,wire.pings().size());pong(player,wire.pings().getLast().id());
                assertTrue(laterTransition.ready(List.of(player)));tick(player);tick(player);assertTrue(later.ready(List.of(player)));
            } finally {later.close();laterTransition.close();}
        } finally {history.close();transition.close();player.remove();}
    }
    @Test void noViewerHistoryNeedsNeitherFlushNorAcknowledgement() {
        try(var history=new ClientDisplayBarrier(List.of(),2)){assertTrue(history.ready(List.of()));}
    }
    @Test void serverRestartReleasesOldBatchesAndReinstallsMonitorDispatcher() {
        var wire=new Wire();var player=new Player(wire,new GameProfile(UUID.randomUUID(),"old_history"));
        var old=new ClientDisplayBarrier(List.of(player),2);monitor();assertEquals(1,wire.pings().size());
        MinecraftServer.stopCleanly();MinecraftServer.init();
        try(var fresh=new ClientDisplayBarrier(List.of(),0)) {
            assertEquals(4,ClientDisplayBarrier.testListenerCount());
            assertFalse(old.ready(List.of(player)));assertTrue(fresh.ready(List.of()));
        } finally {old.close();player.remove();}
    }
    @Test void disconnectDropsQueuedAndInflightPlayerReferencesAndLatePongsCannotReviveThem() {
        var wire=new Wire();var player=player(wire);var sent=new ClientDisplayBarrier(List.of(player),2);monitor();int id=wire.pings().getLast().id();
        var queued=new ClientDisplayBarrier(List.of(player),2);
        try {
            MinecraftServer.getGlobalEventHandler().call(new PlayerDisconnectEvent(player));
            assertEquals(0,ClientDisplayBarrier.testPlayerWaiterCount(player.getUuid()));pong(player,id);tick(player);tick(player);
            assertFalse(sent.ready(List.of(player)));assertFalse(queued.ready(List.of(player)));int count=wire.pings().size();monitor();assertEquals(count,wire.pings().size());
        } finally {sent.close();queued.close();player.remove();}
    }
}
