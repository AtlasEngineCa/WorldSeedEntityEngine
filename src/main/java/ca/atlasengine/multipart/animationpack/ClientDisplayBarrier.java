package ca.atlasengine.multipart.animationpack;

import net.minestom.server.MinecraftServer;
import net.minestom.server.ServerProcess;
import net.minestom.server.entity.Player;
import net.minestom.server.event.Event;
import net.minestom.server.event.EventNode;
import net.minestom.server.event.player.PlayerPacketEvent;
import net.minestom.server.event.player.PlayerTickEndEvent;
import net.minestom.server.event.player.PlayerDisconnectEvent;
import net.minestom.server.event.server.ServerTickMonitorEvent;
import net.minestom.server.network.packet.client.common.ClientPongPacket;
import net.minestom.server.network.packet.server.common.PingPacket;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** Acknowledges a metadata-processing barrier plus subsequent client entity ticks, not GPU frames. */
final class ClientDisplayBarrier implements AutoCloseable {
    private static final AtomicInteger IDS=new AtomicInteger(0x57530000);
    private static final Map<Key,Waiter> REGISTRY=new ConcurrentHashMap<>();
    private static final Map<UUID,Map<Integer,Waiter>> BY_PLAYER=new ConcurrentHashMap<>();
    private static volatile EventNode<Event> dispatcher;
    private static volatile EventNode<Event> dispatcherParent;
    private static volatile ServerProcess dispatcherProcess;
    private static volatile long dispatcherEpoch;
    private static final Object BATCH_LOCK=new Object();
    private static final Map<UUID,Batch> QUEUED=new HashMap<>();
    private static final Map<Key,Batch> IN_FLIGHT=new HashMap<>();
    private static final class Batch {
        final UUID player;final int id=nextPingId();final Set<Waiter> members=new HashSet<>();
        Player target;
        Batch(Player player){target=player;this.player=player.getUuid();}
    }

    private record Key(UUID player,int pingId) {}

    static int nextPingId() { return IDS.incrementAndGet(); }

    /** One shared dispatcher serves all barriers; reconnecting the server replaces the node. */
    private static void ensureDispatcher() {
        EventNode<Event> parent = MinecraftServer.getGlobalEventHandler();
        ServerProcess process = MinecraftServer.process();
        if (dispatcher != null && dispatcherParent == parent && dispatcherProcess == process) return;
        installDispatcher(parent, process);
    }

    private static synchronized void installDispatcher(EventNode<Event> parent, ServerProcess process) {
        if (dispatcher != null && dispatcherParent == parent && dispatcherProcess == process) return;
        if(dispatcher!=null && dispatcherParent!=null)dispatcherParent.removeChild(dispatcher);
        synchronized(BATCH_LOCK) {
            for(var batch:List.copyOf(QUEUED.values()))releaseBatch(batch,true);
            for(var batch:List.copyOf(IN_FLIGHT.values()))releaseBatch(batch,true);
            QUEUED.clear();IN_FLIGHT.clear();
        }
        REGISTRY.clear();BY_PLAYER.clear();dispatcherEpoch++;
        dispatcher=EventNode.all("worldseed-display-barriers");dispatcherParent=parent;dispatcherProcess=process;
        dispatcher.addListener(PlayerPacketEvent.class,event->{
            if(event.getPacket() instanceof ClientPongPacket pong)
                acknowledge(event.getPlayer().getUuid(),pong.id());
        });
        dispatcher.addListener(PlayerTickEndEvent.class,event->tick(event.getPlayer().getUuid()));
        dispatcher.addListener(PlayerDisconnectEvent.class,event->disconnect(event.getPlayer().getUuid()));
        long installedEpoch=dispatcherEpoch;
        // Minestom fires this after instance workers, all TICK_END tasks and viewable packet
        // flush. A detached batch certifies only packets preceding this monitor callback.
        dispatcher.addListener(ServerTickMonitorEvent.class,event->flushNativeHistory(installedEpoch));
        parent.addChild(dispatcher);
    }

    static final class Waiter {
        final int id=IDS.incrementAndGet();
        final AtomicInteger ticks;
        volatile boolean acknowledged,cancelled;
        volatile Batch batch;
        Waiter(int ticks){if(ticks<0)throw new IllegalArgumentException("ticks must be nonnegative");this.ticks=new AtomicInteger(ticks);}
        boolean ready(){return !cancelled && acknowledged && ticks.get()<=0;}
    }

    private final Map<UUID,Waiter> pending=new ConcurrentHashMap<>();
    private final int requiredTicks;
    private volatile boolean closed;
    private final long epoch;

    /** Zero-duration private pose reset. */
    static ClientDisplayBarrier poseReset(Collection<Player> viewers) {return new ClientDisplayBarrier(viewers,2);}
    /** @param ticks client ticks after the acknowledgement; a clock target interpolated over several settles one tick after that ends */
    ClientDisplayBarrier(Collection<Player> viewers,int ticks) {
        if(ticks<0)throw new IllegalArgumentException("ticks must be nonnegative");
        requiredTicks=ticks;
        ensureDispatcher();epoch=dispatcherEpoch;
        for(Player player:viewers)add(player);
    }

    void add(Player player) {
        if (closed || player == null || player.isRemoved()) return;
        ensureDispatcher();
        UUID uuid=player.getUuid();
        synchronized(pending) {
            if(closed || epoch!=dispatcherEpoch || pending.containsKey(uuid))return;
            Waiter waiter=track(uuid);
            // Every barrier of this tick shares one ping per player, sent after the tick's packets.
            // One ping per barrier would answer each with a pong: a thousand models changing state
            // in one tick made the client exceed the server's incoming packet limit and get kicked.
            synchronized(BATCH_LOCK) {
                var batch=QUEUED.computeIfAbsent(uuid,ignored->new Batch(player));
                batch.members.add(waiter);waiter.batch=batch;
            }
        }
    }

    /** Registers a fresh waiter for acknowledgement and tick dispatch. */
    private Waiter track(UUID uuid) {
        Waiter waiter=new Waiter(requiredTicks);pending.put(uuid,waiter);
        REGISTRY.put(new Key(uuid,waiter.id),waiter);
        BY_PLAYER.compute(uuid,(ignored,byId)->{if(byId==null)byId=new ConcurrentHashMap<>();byId.put(waiter.id,waiter);return byId;});
        return waiter;
    }

    boolean ready(Collection<Player> viewers) {
        ensureDispatcher();if(closed || epoch!=dispatcherEpoch)return false;
        for(Player viewer:viewers){Waiter waiter=pending.get(viewer.getUuid());if(waiter==null || !waiter.ready())return false;}
        return true;
    }

    void remove(Player player){remove(player.getUuid());}

    private void remove(UUID uuid) {
        synchronized(pending) {
            Waiter waiter=pending.remove(uuid);
            if(waiter==null)return;
            waiter.cancelled=true;detach(waiter);
            Key key=new Key(uuid,waiter.id);REGISTRY.remove(key,waiter);
            BY_PLAYER.computeIfPresent(uuid,(ignored,byId)->{byId.remove(waiter.id,waiter);return byId.isEmpty()?null:byId;});
        }
    }

    private static void acknowledge(UUID uuid,int id) {
        List<Waiter> batchMembers=null;
        synchronized(BATCH_LOCK) {
            var batch=IN_FLIGHT.remove(new Key(uuid,id));
            if(batch!=null){batchMembers=List.copyOf(batch.members);releaseBatch(batch,false);}
        }
        if(batchMembers!=null){for(var waiter:batchMembers)acknowledgeIndividual(uuid,waiter.id);return;}
        acknowledgeIndividual(uuid,id);
    }
    private static void acknowledgeIndividual(UUID uuid,int id) {
        Waiter waiter=REGISTRY.get(new Key(uuid,id));
        if(waiter!=null && !waiter.cancelled) {
            waiter.acknowledged=true;
            REGISTRY.remove(new Key(uuid,id),waiter);
            if(waiter.ticks.get()<=0)BY_PLAYER.computeIfPresent(uuid,(ignored,byId)->{byId.remove(id,waiter);return byId.isEmpty()?null:byId;});
        }
    }

    private static void detach(Waiter waiter) {
        synchronized(BATCH_LOCK) {
            var batch=waiter.batch;if(batch==null)return;
            waiter.batch=null;batch.members.remove(waiter);
            if(batch.members.isEmpty()) {
                QUEUED.remove(batch.player,batch);IN_FLIGHT.remove(new Key(batch.player,batch.id),batch);batch.target=null;
            }
        }
    }
    private static void releaseBatch(Batch batch,boolean cancel) {
        for(var waiter:batch.members){waiter.batch=null;if(cancel)waiter.cancelled=true;}
        batch.members.clear();batch.target=null;
    }
    private static void flushNativeHistory(long epoch) {
        List<Batch> batches;
        synchronized(BATCH_LOCK) {
            if(epoch!=dispatcherEpoch)return;
            batches=List.copyOf(QUEUED.values());QUEUED.clear();
            for(var batch:batches)if(!batch.members.isEmpty())IN_FLIGHT.put(new Key(batch.player,batch.id),batch);
        }
        for(var batch:batches) {
            Player player;
            synchronized(BATCH_LOCK){player=epoch==dispatcherEpoch && !batch.members.isEmpty()?batch.target:null;}
            if(player!=null)player.sendPacket(new PingPacket(batch.id));
        }
    }
    private static void disconnect(UUID uuid) {
        var waiters=BY_PLAYER.remove(uuid);
        if(waiters!=null)for(var waiter:waiters.values()) {
            waiter.cancelled=true;detach(waiter);REGISTRY.remove(new Key(uuid,waiter.id),waiter);
        }
        synchronized(BATCH_LOCK) {
            var queued=QUEUED.remove(uuid);if(queued!=null)releaseBatch(queued,true);
            var iterator=IN_FLIGHT.entrySet().iterator();
            while(iterator.hasNext()){var entry=iterator.next();if(entry.getKey().player().equals(uuid)){releaseBatch(entry.getValue(),true);iterator.remove();}}
        }
    }

    private static void tick(UUID uuid) {
        var waiters=BY_PLAYER.get(uuid);
        if(waiters==null)return;
        for(var entry:waiters.entrySet()) {
            Waiter waiter=entry.getValue();
            if(waiter.acknowledged && waiter.ticks.getAndUpdate(value->Math.max(0,value-1))<=1)
                waiters.remove(entry.getKey(),waiter);
        }
        BY_PLAYER.computeIfPresent(uuid,(ignored,current)->current==waiters && current.isEmpty()?null:current);
    }

    @Override public void close(){
        synchronized(pending) {
            if(closed)return;
            closed=true;
            for(UUID uuid:List.copyOf(pending.keySet()))remove(uuid);
            pending.clear();
        }
    }

    // Package-private dispatch hooks keep acknowledgement semantics directly testable.
    static void testAcknowledge(UUID player,int id){acknowledge(player,id);}
    static void testTick(UUID player){tick(player);}
    static int testRegistrySize(){return REGISTRY.size();}
    static int testPlayerWaiterCount(UUID player){var waiters=BY_PLAYER.get(player);return waiters==null?0:waiters.size();}
    static int testListenerCount(){return dispatcher!=null && dispatcherParent!=null && dispatcherParent.getChildren().contains(dispatcher)
            && dispatcher.hasListener(PlayerPacketEvent.class) && dispatcher.hasListener(PlayerTickEndEvent.class)
            && dispatcher.hasListener(PlayerDisconnectEvent.class) && dispatcher.hasListener(ServerTickMonitorEvent.class)?4:0;}
    Waiter testTrack(UUID player) {
        ensureDispatcher();
        if(closed || epoch!=dispatcherEpoch)throw new IllegalStateException("Barrier is closed or belongs to an earlier server process");
        return track(player);
    }
    boolean testReady(UUID player){Waiter waiter=pending.get(player);return !closed && waiter!=null && waiter.ready();}
    void testRemove(UUID player){remove(player);}
}
