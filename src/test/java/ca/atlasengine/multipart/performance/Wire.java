package ca.atlasengine.multipart.performance;

import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.entity.Player;
import net.minestom.server.event.player.*;
import net.minestom.server.item.ItemStack;
import net.minestom.server.network.ConnectionState;
import net.minestom.server.network.packet.client.common.ClientPongPacket;
import net.minestom.server.network.packet.server.SendablePacket;
import net.minestom.server.network.packet.server.ServerPacket;
import net.minestom.server.network.packet.server.common.PingPacket;
import net.minestom.server.network.packet.server.play.*;
import net.minestom.server.network.player.GameProfile;
import net.minestom.server.network.player.PlayerConnection;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.*;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertFalse;

/** Minimal client ledger: display item state changes on tick; destruction is immediate. */
final class Wire {
    final Connection connection=new Connection();
    final Player viewer;
    final ArrayDeque<ServerPacket> queue=new ArrayDeque<>();
    final List<Integer> withheld=new ArrayList<>();
    final Map<Integer,ItemStack> pending=new HashMap<>(),rendered=new HashMap<>();
    final Set<Integer> spawned=new HashSet<>();
    final Map<Integer,net.minestom.server.coordinate.Point> positions=new HashMap<>();
    boolean acknowledge=true,bundle,empty;
    Runnable afterReceive=()->{};
    int spawns;
    Wire(net.minestom.server.instance.Instance instance,String name) {
        connection.receiver=queue::add;
        viewer=new Player(connection,new GameProfile(UUID.randomUUID(),name));
        viewer.setAutoViewEntities(false);viewer.setAutoViewable(false);viewer.setInstance(instance,Pos.ZERO).join();
    }
    void tick() {
        var events=MinecraftServer.getGlobalEventHandler();
        // End this fixture's send phase before consuming client packets. Production
        // emits the monitor event after workers/end-tick tasks/viewable flush instead.
        events.call(new net.minestom.server.event.server.ServerTickMonitorEvent(new net.minestom.server.monitoring.TickMonitor(0,0)));
        while(!queue.isEmpty()) {
            var packet=queue.remove();events.call(new PlayerPacketOutEvent(viewer,packet));
            if(!(packet instanceof BundlePacket))empty=false;
            switch(packet) {
                case BundlePacket ignored -> {assertFalse(bundle && empty,"A bundle must hold something");bundle=!bundle;empty=bundle;}
                case MapDataPacket map -> hashMap(map);
                case EntityPositionSyncPacket move -> positions.put(move.entityId(),move.position().endPosition());
                case SpawnEntityPacket spawn -> {spawned.add(spawn.entityId());spawns++;}
                case DestroyEntitiesPacket destroy -> destroy.entityIds().forEach(id->{spawned.remove(id);pending.remove(id);rendered.remove(id);});
                case EntityMetaDataPacket metadata -> {
                    if(spawned.contains(metadata.entityId()))for(var entry:metadata.entries().values())
                        if(entry.value() instanceof ItemStack item)pending.put(metadata.entityId(),item);
                }
                case PingPacket ping -> {
                    if(acknowledge)events.call(new PlayerPacketEvent(viewer,new ClientPongPacket(ping.id())));
                    else withheld.add(ping.id());
                }
                default -> {}
            }
        }
        assertFalse(bundle,"Every draw must finish its visibility bundle");
        afterReceive.run(); // A render may occur after packet handling, before Display.tick.
        rendered.putAll(pending);
        events.call(new PlayerTickEndEvent(viewer));
    }
    /** Shown models or bones; map items belong to the frames that upload maps. */
    static boolean draws(ItemStack item){return !item.isAir() && item.material()!=net.minestom.server.item.Material.FILLED_MAP;}
    long visible(){return rendered.values().stream().filter(Wire::draws).count();}
    /** Everything this client was sent as map data, in order: equal hashes mean identical wire output. */
    long mapHash=1125899906842597L;
    private void hashMap(MapDataPacket map) {
        var c=map.colorContent();if(c==null)return;
        long geometry=Objects.hash(map.mapId(),c.columns(),c.rows(),c.x(),c.z());
        mapHash=(mapHash*1000003^geometry)*1000003^Arrays.hashCode(c.data());
    }
    void acknowledgePending() {
        acknowledge=true;
        for(int id:withheld)MinecraftServer.getGlobalEventHandler().call(new PlayerPacketEvent(viewer,new ClientPongPacket(id)));
        withheld.clear();
    }

    /** Hands every packet sent to the player straight to the ledger. */
    private static final class Connection extends PlayerConnection {
        Consumer<ServerPacket> receiver=packet->{};
        @Override public void sendPacket(SendablePacket packet) {
            receiver.accept((ServerPacket)SendablePacket.extractServerPacket(ConnectionState.PLAY,packet));
        }
        @Override public SocketAddress getRemoteAddress(){return new InetSocketAddress("127.0.0.1",25565);}
    }
}
