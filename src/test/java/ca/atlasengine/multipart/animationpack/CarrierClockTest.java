package ca.atlasengine.multipart.animationpack;

import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.entity.Player;
import net.minestom.server.instance.InstanceContainer;
import net.minestom.server.network.packet.server.play.EntityMetaDataPacket;
import org.junit.jupiter.api.*;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** The playback clock as clients at different frame rates see it. */
class CarrierClockTest {
    private static final int LAG=3;
    private static InstanceContainer instance;
    @BeforeAll static void start() {
        MinecraftServer.init();
        instance=MinecraftServer.getInstanceManager().createInstanceContainer();instance.loadChunk(0,0).join();
    }
    @AfterAll static void stop(){MinecraftServer.stopCleanly();}

    /** One client and the server's display, both at 20 ticks a second. */
    private static final class Rig {
        final GpuCarrierDisplay display=new GpuCarrierDisplay(instance,Pos.ZERO);
        final Map<Player,NativeHistoryBatchTest.Wire> wires=new LinkedHashMap<>();
        final Map<Player,VanillaDisplayClock> clocks=new LinkedHashMap<>();
        int sequence;
        /** Milliseconds, for the display's own clock. */
        double time;
        Rig() {
            try {
                var nanos=GpuCarrierDisplay.class.getDeclaredField("nanos");nanos.setAccessible(true);
                nanos.set(display,(java.util.function.LongSupplier)()->(long)(time*1e6));
            } catch(ReflectiveOperationException e){throw new AssertionError(e);}
        }
        Player join() {
            var wire=new NativeHistoryBatchTest.Wire();var player=NativeHistoryBatchTest.player(wire);
            player.setInstance(instance,Pos.ZERO).join();wire.packets.clear();
            wires.put(player,wire);clocks.put(player,new VanillaDisplayClock());
            return player;
        }
        void server(Runnable tick){display.update(tick);}
        void commit(){sequence++;display.runClock(sequence,LAG);}
        /** @param late targets sent this tick wait for the next */
        void client(boolean late) {
            time+=50;
            wires.forEach((player,wire)->{
                if(!late){
                    for(var packet:wire.packets)if(packet instanceof EntityMetaDataPacket meta && meta.entityId()==display.entity().getEntityId())clocks.get(player).receive(meta);
                    wire.packets.clear();
                }
                clocks.get(player).tick();
            });
        }
        double draw(Player player,double partial){return clocks.get(player).draw(partial,sequence);}
    }

    private record Playback(double error,double leastLag,double meanLag,double mostLag){}
    /** Plays 200 seconds; 3% of the frames take twice as long. */
    private static Playback play(double fps,double lateTicks) {
        var rig=new Rig();var viewer=rig.join();rig.display.setProgress(0,0);rig.display.addViewer(viewer);
        var random=new Random(5);
        double time=.21,last=0,lastClock=0,squares=0,sum=0,least=99,most=-99;int frames=0;
        for(int tick=0;tick<4000;tick++) {
            rig.server(rig::commit);rig.client(random.nextDouble()<lateTicks);
            for(;time<tick+1;time+=20/fps*(random.nextDouble()<.03?2:1)) {
                double clock=rig.draw(viewer,time-tick),lag=rig.sequence+time-tick-clock;
                if(tick>60) {
                    double error=(clock-lastClock)-(time-last);squares+=error*error;frames++;sum+=lag;
                    least=Math.min(least,lag);most=Math.max(most,lag);
                }
                last=time;lastClock=clock;
            }
        }
        return new Playback(Math.sqrt(squares/frames),least,sum/frames,most);
    }
    @Test void everyFrameRatePlaysEvenlyThreeTicksBehind() {
        for(double late:new double[]{0,.1})for(double fps:new double[]{20,25,30,60,144}) {
            var play=play(fps,late);String at=fps+" fps, "+late+" late: "+play;
            assertTrue(play.error()<(fps<30?.45:fps<60?.2:.06),at);
            assertTrue(play.meanLag()<(fps<30?4.5:3.8) && play.mostLag()<(fps<30?7.5:fps<60?6:5),at);
            assertTrue(play.leastLag()>=LAG-.01,at);
        }
    }

    @Test void theClockNeverPassesTheLastCommitWhenTheStreamPauses() {
        for(double fps:new double[]{25,60,144}) {
            var rig=new Rig();var viewer=rig.join();rig.display.setProgress(0,0);rig.display.addViewer(viewer);
            var random=new Random(9);double time=.1,last=0;int pause=0,rested=0;
            for(int tick=0;tick<3000;tick++) {
                if(pause==0 && random.nextInt(12)==0)pause=1+random.nextInt(8);
                boolean paused=pause>0;if(paused)pause--;
                rested=paused?rested+1:0;
                rig.server(()->{if(paused)rig.display.restClock(rig.sequence,LAG);else rig.commit();});
                rig.client(false);
                for(;time<tick+1;time+=20/fps) {
                    double clock=rig.draw(viewer,time-tick);
                    assertTrue(clock<=rig.sequence+1e-6 && clock>=last-1e-6,fps+" fps, tick "+tick+": "+last+" to "+clock+" of "+rig.sequence);
                    if(rested>LAG+1)assertEquals(rig.sequence,clock,1e-6);
                    last=clock;
                }
            }
        }
    }

    @Test void anItemChangeInTheMiddleOfAGlideDoesNotMoveTheClock() {
        var rig=new Rig();rig.display.setItem(new RuntimePoseTransport.Binding(1,"test:model"));var viewer=rig.join();rig.display.setProgress(0,0);rig.display.addViewer(viewer);
        double last=0;
        for(int tick=0;tick<200;tick++) {
            boolean change=tick%7==3;
            rig.server(()->{if(change){rig.display.setHidden(true);rig.display.setHidden(false);}rig.commit();});
            rig.client(false);
            for(int frame=0;frame<8;frame++) {
                double clock=rig.draw(viewer,frame/8d);
                if(tick>40)assertEquals(1/8d,clock-last,.13,"tick "+tick);
                last=clock;
            }
        }
    }

    @Test void aJoiningViewerMergesIntoTheRunningClock() {
        for(int offset=0;offset<GpuCarrierDisplay.GLIDE_EVERY;offset++) {
            var rig=new Rig();var viewer=rig.join();rig.display.setProgress(0,0);rig.display.addViewer(viewer);
            for(int i=0;i<40+offset;i++){rig.server(rig::commit);rig.client(false);rig.draw(viewer,.9);}
            var late=rig.join();rig.display.primeViewer(late,rig.sequence);
            rig.server(rig::commit);rig.client(false);
            rig.display.showViewer(late,rig.sequence);
            rig.server(rig::commit);rig.client(false);double last=rig.draw(late,.9);
            rig.server(()->{rig.display.unfreezeViewer(late,rig.sequence);rig.commit();});rig.client(false);
            for(int tick=0;tick<30;tick++) {
                for(double partial:new double[]{0,.45,.9}) {
                    double clock=rig.draw(late,partial),others=rig.draw(viewer,partial);
                    assertTrue(clock>=last-1e-6 && clock<=rig.sequence,"offset "+offset+" tick "+tick+": "+last+" to "+clock);
                    if(tick>12)assertEquals(others,clock,.3,"offset "+offset+" tick "+tick);
                    last=clock;
                }
                rig.server(rig::commit);rig.client(false);
            }
        }
    }

    /** The client's ticks last 50 ms at any speed of the server, so its glides must last longer when the server is slow. */
    @Test void theClockRunsEvenlyOnASlowServer() {
        for(double ticksPerSecond:new double[]{18,15,12,8}) {
            var rig=new Rig();var viewer=rig.join();rig.display.setProgress(0,0);rig.display.addViewer(viewer);
            double owed=0,last=0,share=ticksPerSecond/20;
            for(int tick=0;tick<1200;tick++) {
                owed+=share;
                if(owed>=1){owed--;rig.server(rig::commit);}
                rig.client(false);
                for(double partial:new double[]{.25,.5,.75,1}) {
                    double clock=rig.draw(viewer,partial),moved=(clock-last)*4;
                    if(tick>100) {
                        assertEquals(share,moved,.3,ticksPerSecond+" ticks a second, tick "+tick);
                        assertTrue(clock<=rig.sequence-LAG+2,ticksPerSecond+" ticks a second: "+clock+" of "+rig.sequence);
                    }
                    last=clock;
                }
            }
        }
    }

    /** What a lost packet does to a connection. */
    @Test void theClockRunsThroughATargetThatIsThreeTicksLate() {
        for(int phase=0;phase<GpuCarrierDisplay.GLIDE_EVERY;phase++) {
            var rig=new Rig();var viewer=rig.join();rig.display.setProgress(0,0);rig.display.addViewer(viewer);
            double last=0;
            for(int tick=0;tick<120;tick++) {
                rig.server(rig::commit);
                int into=(tick-60-phase)%30;rig.client(tick>60 && into>=0 && into<3);
                double clock=rig.draw(viewer,1);
                if(tick>40)assertTrue(clock-last>.5,"phase "+phase+", tick "+tick+": "+last+" to "+clock);
                last=clock;
            }
        }
    }

    @Test void aStalledServerIsPassedByAFewTicksAtMostAndTheLagComesBack() {
        for(int before=0;before<GpuCarrierDisplay.GLIDE_EVERY;before++) {
            var rig=new Rig();var viewer=rig.join();rig.display.setProgress(0,0);rig.display.addViewer(viewer);
            for(int i=0;i<30+before;i++){rig.server(rig::commit);rig.client(false);rig.draw(viewer,.9);}
            double last=0;
            for(int i=0;i<20;i++){rig.client(false);last=rig.draw(viewer,.9);assertTrue(last<=rig.sequence+GpuCarrierDisplay.GLIDE-LAG+1e-6);}
            for(int i=0;i<20;i++) {
                rig.server(rig::commit);rig.client(false);
                double clock=rig.draw(viewer,.9);assertTrue(clock>=last-1e-6);last=clock;
            }
            assertEquals(LAG,rig.sequence+.9-last,.3);
        }
    }

    /** A display out of view keeps the progress of the last frame that drew it, and every new target starts from there. */
    @Test void theClockKeepsUpWhileTheModelIsOutOfView() {
        var random=new Random(3);double worst=0;int late=0,returns=400;
        for(int round=0;round<returns;round++) {
            var rig=new Rig();var viewer=rig.join();rig.display.setCullBox(20);rig.display.setProgress(0,0);rig.display.addViewer(viewer);
            double leaves=30+random.nextDouble()*20;int returnsAt=(int)leaves+25+random.nextInt(300);double time=random.nextDouble()*.3;
            for(int tick=0;tick<returnsAt;tick++) {
                rig.server(rig::commit);rig.client(random.nextDouble()<.1);
                for(;time<tick+1;time+=20d/60)if(time<leaves || !rig.clocks.get(viewer).culled())rig.draw(viewer,time-tick);
            }
            rig.server(rig::commit);rig.client(false);
            double lag=rig.sequence-rig.draw(viewer,0);worst=Math.max(worst,lag);if(lag>10)late++;
        }
        assertTrue(worst<=10,late+" of "+returns+" models came back into view up to "+Math.round(worst)+" ticks late");
    }

    @Test void theClockRunsToTheEndOfTheSequence() {
        var display=new GpuCarrierDisplay(instance,Pos.ZERO);
        display.runClock(NativePoseStream.MAX_ORBIT_SEQUENCE,1);
    }
}
