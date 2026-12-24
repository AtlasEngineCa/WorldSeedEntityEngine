package ca.atlasengine.multipart.animationpack;

import net.minestom.server.MinecraftServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ClientDisplayBarrierTest {
    @BeforeAll static void init(){MinecraftServer.init();}
    @AfterAll static void stop(){MinecraftServer.stopCleanly();}

    @Test void zeroTicksStillRequiresAcknowledgement() {
        var w=new ClientDisplayBarrier.Waiter(0);
        assertFalse(w.ready());w.acknowledged=true;assertTrue(w.ready());
    }

    @Test void acknowledgedBarrierWaitsForRequiredTicks() {
        var w=new ClientDisplayBarrier.Waiter(2);w.acknowledged=true;
        assertFalse(w.ready());w.ticks.decrementAndGet();assertFalse(w.ready());
        w.ticks.decrementAndGet();assertTrue(w.ready());
    }

    @Test void negativeTicksAreRejected() {
        assertThrows(IllegalArgumentException.class,()->new ClientDisplayBarrier.Waiter(-1));
        assertThrows(IllegalArgumentException.class,()->new ClientDisplayBarrier(List.of(),-1));
    }

    @Test void barriersAndViewersHaveIsolatedAcknowledgements() {
        UUID a=UUID.randomUUID(),b=UUID.randomUUID();
        var first=new ClientDisplayBarrier(List.of(),1);var second=new ClientDisplayBarrier(List.of(),2);
        var aWaiter=first.testTrack(a);var bWaiter=second.testTrack(b);
        ClientDisplayBarrier.testAcknowledge(a,aWaiter.id);
        assertEquals(1,ClientDisplayBarrier.testRegistrySize());
        ClientDisplayBarrier.testTick(a);
        assertEquals(0,ClientDisplayBarrier.testPlayerWaiterCount(a));
        assertTrue(first.testReady(a));
        assertFalse(second.testReady(b));
        ClientDisplayBarrier.testAcknowledge(b,bWaiter.id);
        ClientDisplayBarrier.testTick(b);assertFalse(bWaiter.ready());
        ClientDisplayBarrier.testTick(b);assertTrue(bWaiter.ready());
        first.close();second.close();
    }

    @Test void closeAndRemovalDropRegistrationsAndLatePongsAreIgnored() {
        UUID player=UUID.randomUUID();var barrier=new ClientDisplayBarrier(List.of(),0);
        var waiter=barrier.testTrack(player);int before=ClientDisplayBarrier.testRegistrySize();
        assertTrue(before>0);
        barrier.testRemove(player);
        ClientDisplayBarrier.testAcknowledge(player,waiter.id);
        assertFalse(waiter.ready());assertEquals(before-1,ClientDisplayBarrier.testRegistrySize());
        var another=barrier.testTrack(player);barrier.close();barrier.close();
        ClientDisplayBarrier.testAcknowledge(player,another.id);
        assertFalse(barrier.testReady(player));
        assertFalse(another.ready());assertEquals(0,ClientDisplayBarrier.testRegistrySize());
    }

    @Test void listenerPairIsSharedAcrossBarriers() {
        var initial=new ClientDisplayBarrier(List.of(),0);initial.testTrack(UUID.randomUUID());
        int listeners=ClientDisplayBarrier.testListenerCount();initial.close();
        var barriers=List.of(new ClientDisplayBarrier(List.of(),0),new ClientDisplayBarrier(List.of(),0),new ClientDisplayBarrier(List.of(),0));
        barriers.forEach(barrier->barrier.testTrack(UUID.randomUUID()));
        assertEquals(listeners,ClientDisplayBarrier.testListenerCount());
        barriers.forEach(ClientDisplayBarrier::close);
    }
}
