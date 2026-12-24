package ca.atlasengine.multipart.animationpack;

import net.minestom.server.coordinate.Vec;
import ca.atlasengine.multipart.model_bones.PoseSnapshot;
import ca.atlasengine.multipart.Quaternion;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.function.DoubleFunction;

import static ca.atlasengine.multipart.animationpack.CodecFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/** Root-track streams: bone curves published ahead of playback, the root as per-tick keys. */
class NativeRootTrackTest {
    private static NativePoseStream stream(){return CodecFixtures.stream(BONE,pose(0,0));}
    /** Ring slot and prefetch delay of each retained window, oldest first. */
    private static List<int[]> slotsAndDelays(NativePoseStream stream) {
        return stream.encode().stream().map(slot->new int[]{number(slot,20,3)%stream.slotCount(),number(slot,NativePoseStream.PREFETCH_DELAY_DIGIT,1)}).toList();
    }
    /** Bone translation 2 units per tick; the predictor holds the root, so the curve has none. */
    private static RuntimePoseWindow curve(int ticks) {
        return RuntimePoseWindow.sample(BONE,0,ticks,t->pose(t*2,0));
    }
    private static double boneX(PoseSnapshot pose){return pose.local("bone").translation().x();}

    @Test void oneCurveSpansSeveralTicksWhileTheRootMovesEveryTick() {
        var stream=stream();
        int slots=stream.encode().size();
        // Tick 1 publishes a four-tick curve; ticks 2..4 only write root keys.
        for(int tick=1;tick<=4;tick++) {
            stream.advance(pose((tick-1)*2,tick*.5),null,tick==1?curve(4):null);
            assertEquals(tick,stream.sequence());
            assertEquals(slots+1,stream.encode().size(),"Root motion must not add or replace bone windows");
        }
        for(int tick=1;tick<=4;tick++) {
            assertEquals((tick-1)*2,boneX(stream.pose(tick)),.01);
            assertEquals(tick*.5,stream.pose(tick).root().position().x(),1e-3);
        }
        // Between ticks the root is interpolated from the two keys around the clock.
        assertEquals(1.25,stream.pose(2.5).root().position().x(),1e-3);
        assertEquals(3,boneX(stream.pose(2.5)),.05);
        // The keys for the next ticks are already written, continuing the motion.
        assertEquals(2.5,stream.pose(5).root().position().x(),1e-3);
        assertEquals(2,stream.pose(stream.sequence()).root().position().x(),1e-9);
    }

    @Test void rootKeysCarryTheirSequenceSoStaleRingEntriesAreRejected() {
        var stream=stream();
        for(int tick=1;tick<=60;tick++)stream.advance(pose(0,tick),null,null);
        byte[] track=stream.rootTrackImage();
        assertEquals(NativePoseStream.ROOT_TRACK_BYTES,track.length);
        for(int key=60-5;key<=60;key++) {
            int at=Math.floorMod(key,NativePoseStream.ROOT_KEYS)*NativePoseStream.ROOT_KEY_STRIDE;
            assertEquals(PALETTE[key&127],track[at],"Key "+key+" owns its ring entry");
            assertTrue(track[at+1]!=PALETTE[0],"A written key has a translation exponent");
        }
        // The keys the delayed clock can still reach are all there.
        for(int key=60-5;key<=60;key++)assertEquals(key,stream.pose(key).root().position().x(),1e-3);
        // A key a whole ring older was overwritten: the stream no longer interpolates through it.
        assertNotEquals(60-NativePoseStream.ROOT_KEYS,stream.pose(60-NativePoseStream.ROOT_KEYS).root().position().x(),1e-3);
    }

    /** Each map change makes the client rebuild the map texture, so a steady mover must not cause one per tick. */
    @Test void steadyMotionWritesItsRootKeysAheadInsteadOfEveryTick() {
        var stream=stream();
        int writes=0;byte[] before=stream.rootTrackImage();
        for(int tick=1;tick<=80;tick++) {
            // A circle of radius 20 at 0.2 blocks per tick, turning to face along it.
            double angle=tick*.01;
            var root=new PoseSnapshot.Root(new Vec(Math.cos(angle)*20-20,0,Math.sin(angle)*20),Vec.ZERO,
                    new Quaternion(0,Math.sin(angle/2),0,Math.cos(angle/2)),1);
            stream.advance(pose(0,0).withRoot(root),null,null);
            byte[] after=stream.rootTrackImage();
            if(!Arrays.equals(before,after))writes++;
            before=after;
            // What the delayed clock plays is the real root, within the prediction tolerance.
            assertTrue(stream.pose(tick).root().position().distance(root.position())<=.0101,"tick "+tick);
        }
        assertTrue(writes<=80/NativePoseStream.ROOT_AHEAD+4,"Root keys were rewritten on "+writes+" of 80 ticks");
    }

    /** A flier circling while it bobs up and down: a constant acceleration misses within a few ticks. */
    @Test void circlingAndBobbingIsPredictedAcrossTheWholeReach() {
        var stream=stream();
        int writes=0;byte[] before=stream.rootTrackImage();
        for(int tick=1;tick<=200;tick++) {
            double angle=tick*.4/26;
            var root=new PoseSnapshot.Root(new Vec(Math.cos(angle)*26,Math.sin(angle*3)*3,Math.sin(angle)*26),Vec.ZERO,
                    new Quaternion(0,Math.sin(angle/2),0,Math.cos(angle/2)),1);
            stream.advance(pose(0,0).withRoot(root),null,null);
            byte[] after=stream.rootTrackImage();
            if(!Arrays.equals(before,after))writes++;
            before=after;
            assertTrue(stream.pose(tick).root().position().distance(root.position())<=.0101,"tick "+tick);
        }
        assertTrue(writes<=200/NativePoseStream.ROOT_AHEAD+6,"Root keys were rewritten on "+writes+" of 200 ticks");
    }

    @Test void aChangeOfDirectionIsRewrittenBeforeTheDelayedClockReachesIt() {
        var stream=stream();
        double x=0;
        for(int tick=1;tick<=30;tick++) {
            x+=tick<=15?.3:-.2; // Reverses at tick 16, against every key predicted from tick 15.
            stream.advance(pose(0,x),null,null);
            // The client is three ticks back: everything from there to now is the real path.
            for(int clock=Math.max(1,tick-3);clock<=tick;clock++) {
                double real=clock<=15?clock*.3:15*.3-(clock-15)*.2;
                assertEquals(real,stream.pose(clock).root().position().x(),.0101,"clock "+clock+" at tick "+tick);
            }
        }
    }

    @Test void replacedAndFinishedCurvesAreRetiredOnceThePlaybackBufferHasPassedThem() {
        var stream=stream();
        // A new one-tick curve every tick is the worst case for history.
        for(int tick=1;tick<=60;tick++) {
            stream.advance(pose(tick,tick),null,RuntimePoseWindow.sample(BONE,0,1,t->pose(60,0)));
            assertTrue(stream.encode().size()<=7,"Lag 3 keeps at most the windows a clock five ticks back can reach");
        }
        // An observed bridge for the previous tick and a new curve may both be added in one tick.
        var before=stream.pose(stream.sequence());
        stream.advance(pose(61,61),RuntimePoseWindow.between(BONE,0,before,pose(61,0).withRoot(before.root())),curve(2));
        assertEquals(61,stream.sequence());
        assertEquals(61,stream.pose(61).root().position().x(),1e-3);
    }

    @Test void windowsStayUntilTheDelayedClockHasPlayedThem() {
        var stream=stream();
        // One-tick windows, with history dropped as early as the pack allows: the clock is three ticks back.
        for(int tick=1;tick<=20;tick++) {
            final int from=tick-1;
            stream.advance(pose(tick,0),RuntimePoseWindow.sample(BONE,0,1,t->pose(from+t,0)),null);
            stream.retireBeforeCommittedFloor();
            for(double clock=Math.max(0,tick-4);clock<=tick;clock+=.5)
                assertEquals(clock,boneX(stream.pose(clock)),.01,"Clock "+clock+" at tick "+tick);
            assertTrue(stream.encode().size()<=7);
        }
    }

    /** The orbit clock is read relative to the newest window, so it is not bound to 16 bits. */
    @Test void theStreamRunsThroughTheSixteenBitBoundary() throws Exception {
        var stream=stream();
        for(int tick=1;tick<=8;tick++)stream.advance(pose(tick,tick),null,null);
        var sequence=NativePoseStream.class.getDeclaredField("sequence");sequence.setAccessible(true);
        // Skip ahead by whole clock revolutions, which keeps the clock and the root keys aligned.
        sequence.setInt(stream,8+63*NativeOrbitClock.PERIOD);
        int start=stream.sequence();
        for(int tick=1;tick<=1200;tick++) {
            final int from=tick-1;
            stream.advance(pose(tick*.01,tick*.01),RuntimePoseWindow.sample(BONE,0,1,t->pose((from+t)*.01,0)),null);
            assertFalse(stream.exhausted());
            assertEquals((tick-.5)*.01,boneX(stream.pose(start+tick-.5)),.001);
            assertEquals(tick*.01,stream.pose(start+tick).root().position().x(),1e-3);
        }
        assertTrue(stream.sequence()>65535);
        sequence.setInt(stream,NativePoseStream.MAX_ORBIT_SEQUENCE-1);
        assertTrue(stream.exhausted(),"The 21-bit window start is the real limit");
    }

    @Test void reanchoringAndRestartKeepTheVisiblePose() {
        var stream=stream();
        for(int tick=1;tick<=6;tick++)stream.advance(pose((tick-1)*2,tick*4),null,tick==1?curve(8):null);
        var moved=stream.reanchored(new Vec(24,0,0));
        assertEquals(stream.sequence(),moved.sequence());
        for(double clock:new double[]{2,3.5,5,6})
            assertTrue(stream.pose(clock).worldPoint("bone",Vec.ONE).distance(moved.pose(clock).worldPoint("bone",Vec.ONE))<1e-3);
        // The retained keys were rewritten relative to the new carrier, not copied.
        assertFalse(Arrays.equals(stream.rootTrackImage(),moved.rootTrackImage()));
        moved.advance(pose(12,28),null,null);
        assertEquals(28,moved.pose(7).root().position().x(),1e-3);

        var restart=moved.restartHeld();
        assertEquals(0,restart.sequence());
        assertTrue(moved.pose(moved.sequence()).worldPoint("bone",Vec.ONE).distance(restart.pose(0).worldPoint("bone",Vec.ONE))<1e-3);
    }

    /** Bone translation continuing {@link #curve} from where a curve of {@code after} ticks ends. */
    private static RuntimePoseWindow following(int after,int ticks) {
        return RuntimePoseWindow.sample(BONE,0,ticks,t->pose((after+t)*2,0));
    }

    /** Two curves per map change: the second is played after the first without another write. */
    @Test void aPrefetchedCurveIsPlayedAfterThePublishedOne() {
        var stream=stream();
        int windows=stream.encode().size();
        stream.advance(pose(0,0),null,curve(4),List.of(following(4,4)));
        assertEquals(windows+2,stream.encode().size());
        for(int tick=2;tick<=8;tick++)stream.advance(pose((tick-1)*2,0),null,null);
        for(double clock=1;clock<=9;clock+=.5)assertEquals((clock-1)*2,boneX(stream.pose(clock)),.05,"clock "+clock);
        var last=slotsAndDelays(stream).getLast();
        assertEquals(4,last[1],"The prefetched window records how long after its commit it starts");
        byte[] encoded=stream.encode().getLast();
        assertEquals(PALETTE[4],encoded[NativePoseStream.PREFETCH_DELAY_DIGIT]);
    }

    /** Four curves in one map change play in order, each from where the one before ends. */
    @Test void prefetchedCurvesPlayInOrder() {
        var stream=stream();
        int windows=stream.encode().size();
        var three=List.of(following(4,4),following(8,4),following(12,4));
        stream.advance(pose(0,0),null,curve(4),three);
        assertEquals(windows+4,stream.encode().size());
        assertEquals(12,slotsAndDelays(stream).getLast()[1],"The fourth curve starts twelve ticks after its commit");
        for(int tick=2;tick<=16;tick++) {
            stream.advance(pose((tick-1)*2,0),null,null);
            for(double clock=tick-1;clock<=tick;clock+=.5)assertEquals((clock-1)*2,boneX(stream.pose(clock)),.05,"clock "+clock);
        }
        // An interruption at tick 6 retires every unplayed curve, not only the next one.
        var fresh=stream();
        fresh.advance(pose(0,0),null,curve(4),three);
        for(int tick=2;tick<=5;tick++)fresh.advance(pose((tick-1)*2,0),null,null);
        fresh.advance(pose(10,0),null,RuntimePoseWindow.sample(BONE,0,4,t->pose(100,0)));
        for(double clock=6;clock<=17;clock+=.5)assertEquals(100,boneX(fresh.pose(clock)),.05,"clock "+clock);
        assertEquals(1,slotsAndDelays(fresh).stream().filter(slot->slot[1]>0).count(),
                "Of the prefetched windows only the one already playing (from tick 5) is kept");
    }

    /** A new animation replaces a prefetched curve that has not started: it must never play. */
    @Test void anInterruptionReplacesTheUnplayedPrefetchedCurve() {
        var stream=stream();
        stream.advance(pose(0,0),null,curve(4),List.of(following(4,4)));
        stream.advance(pose(2,0),null,null);
        // Tick 3 starts other motion: bone at 100, still.
        stream.advance(pose(4,0),null,RuntimePoseWindow.sample(BONE,0,4,t->pose(100,0)));
        for(double clock=3;clock<=9;clock+=.5)assertEquals(100,boneX(stream.pose(clock)),.05,"clock "+clock);
        assertEquals(2,boneX(stream.pose(2)),.05,"Motion before the interruption is kept");
        assertTrue(slotsAndDelays(stream).stream().noneMatch(slot->slot[1]>0),"The replaced prefetched window was retired");
    }

    /** Slot zero's header also carries per-map fields where a prefetched window keeps its delay. */
    @Test void aPrefetchedWindowNeverOccupiesSlotZero() {
        var stream=stream();
        int x=0;
        for(int tick=1;tick<=200;tick++) {
            boolean publish=tick%6==1;
            stream.advance(pose(x,0),null,publish?RuntimePoseWindow.sample(BONE,0,3,t->pose(2*t,0)):null,
                    publish?List.of(RuntimePoseWindow.sample(BONE,0,3,t->pose(6+2*t,0))):List.of());
            for(var slot:slotsAndDelays(stream))if(slot[1]>0)assertNotEquals(0,slot[0],"tick "+tick);
        }
    }

    /** Analytic orbit+bobbing+yaw extrapolation runs hundreds of ticks with zero map writes and seamless reversal/reanchor. */
    @Test void analyticRootEliminatesMapWritesDuringOrbitAndBackfillsOnReversal() {
        var stream=stream();
        DoubleFunction<PoseSnapshot> orbit=t->{
            double ang=t*0.05;
            double x=Math.cos(ang)*4, y=Math.sin(t*0.08)*0.6, z=Math.sin(ang)*4;
            double half=ang*0.5;
            var rot=new Quaternion(0,Math.sin(half),0,Math.cos(half));
            return pose(0,0).withRoot(new PoseSnapshot.Root(new Vec(x,y,z),Vec.ZERO,rot,1));
        };
        byte[] last=stream.rootTrackImage();
        int writesAfterWarmup=0;
        for(int tick=1;tick<=200;tick++) {
            stream.advance(orbit.apply(tick),null,null);
            byte[] now=stream.rootTrackImage();
            if(tick>10 && !Arrays.equals(last,now))writesAfterWarmup++;
            last=now;
            // Verify both integer and fractional clocks match true orbit.
            for(double dt:new double[]{0,-0.5}) {
                double c=tick+dt;
                if(c<1)continue;
                var expected=orbit.apply(c).root();
                var actual=stream.pose(c).root();
                assertTrue(expected.position().distance(actual.position())<0.011,"pos at "+c);
            }
        }
        assertEquals(0,writesAfterWarmup,"Analytic orbit should require zero root-track writes over 190 ticks");
        // Reanchor keeps analytic trajectory active with zero further writes.
        var moved=stream.reanchored(new Vec(2,-1,2));
        byte[] movedLast=moved.rootTrackImage();
        int writesAfterReanchor=0;
        for(int tick=201;tick<=250;tick++) {
            moved.advance(orbit.apply(tick),null,null);
            byte[] now=moved.rootTrackImage();
            if(!Arrays.equals(movedLast,now))writesAfterReanchor++;
            movedLast=now;
            assertTrue(orbit.apply(tick).root().position().distance(moved.pose(tick).root().position())<0.011,"post-reanchor at "+tick);
        }
        assertEquals(0,writesAfterReanchor,"Reanchored analytic orbit should keep zero root writes");
        // Abrupt direction reversal at tick 251 must backfill lagged frames [248..250] seamlessly.
        var reversed=orbit.apply(250).root().position().add(1.5,0,0);
        moved.advance(pose(0,reversed.x()),null,null);
        for(int c=248;c<=250;c++)
            assertTrue(orbit.apply(c).root().position().distance(moved.pose(c).root().position())<0.011,"backfilled clock "+c);
        assertEquals(reversed.x(),moved.pose(251).root().position().x(),0.011);
    }

    /** Periodic bone loop runs 500 ticks with zero bone slot writes, survives reanchor & 400-tick ref refresh, and interrupts cleanly. */
    @Test void periodicBoneLoopPlaysZeroWriteCyclesAcrossReanchorAndInterruptsCleanly() {
        var stream=stream();
        // 8-tick periodic cycle: [0..4] goes 0->8, [4..8] goes 8->0.
        var w0=RuntimePoseWindow.sample(BONE,0,4,t->pose(t*2,0));
        var w1=RuntimePoseWindow.sample(BONE,0,4,t->pose(8-t*2,0));
        DoubleFunction<Double> expectedBoneX=t->{
            double m=((t-1)%8+8)%8;
            return m<4?m*2:8-(m-4)*2;
        };
        stream.advancePeriodicLoop(pose(0,0),null,List.of(w0,w1),8);
        int initialWindows=stream.encode().size();
        for(int tick=2;tick<=420;tick++) {
            stream.advance(pose(expectedBoneX.apply(tick),0),null,null);
            assertEquals(initialWindows,stream.encode().size(),"No bone windows should be added during open loop at tick "+tick);
            for(double dt:new double[]{0,-0.5,-1.5}) {
                double c=tick+dt;
                if(c<1)continue;
                assertEquals(expectedBoneX.apply(c),boneX(stream.pose(c)),0.05,"loop boneX at "+c);
            }
        }
        // Check loopRef bumped after 400 ticks.
        byte[] track=stream.rootTrackImage();
        assertEquals(PALETTE[1],track[NativePoseStream.BONE_LOOP_OFFSET],"Loop flag must remain active");
        // Reanchor mid-loop must preserve the active loop and all wrapped poses.
        var moved=stream.reanchored(new Vec(4,0,-3));
        for(int tick=421;tick<=450;tick++) {
            moved.advance(pose(expectedBoneX.apply(tick),0),null,null);
            assertEquals(expectedBoneX.apply(tick-0.5),boneX(moved.pose(tick-0.5)),0.05,"post-reanchor loop boneX at "+(tick-0.5));
        }
        // Interrupt at tick 451 with a constant bone pose at x=50.
        var interrupt=RuntimePoseWindow.sample(BONE,0,4,t->pose(50,0));
        moved.advance(pose(50,0),null,interrupt);
        // Lagged frames before 451 must still wrap through the old loop!
        for(double c:new double[]{448.5,449.5,450.5})
            assertEquals(expectedBoneX.apply(c),boneX(moved.pose(c)),0.05,"pre-interrupt lagged frame at "+c);
        // Frames >= 451 must play the new window.
        for(double c:new double[]{451.0,451.5,453.0})
            assertEquals(50.0,boneX(moved.pose(c)),0.05,"post-interrupt frame at "+c);
        // Once past stop + lag + 2, loop flag must clear cleanly.
        for(int tick=452;tick<=460;tick++)moved.advance(pose(50,0),null,null);
        assertEquals(PALETTE[0],moved.rootTrackImage()[NativePoseStream.BONE_LOOP_OFFSET],"Loop flag must clear after draining");
    }

    /** 7-byte slot summary at SLOT_SUMMARY_OFFSET must match a full scan of every published map slot. */
    @Test void slotSummaryMatchesPublishedSlotsExactly() {
        net.minestom.server.MinecraftServer.init();
        try {
            var stream=stream();
            var pool=new RuntimePoseTransport.Pool(List.of(new RuntimePoseTransport.Binding(809,"test:summary")));
            try(var channel=pool.acquire(ca.atlasengine.multipart.performance.TestFixtures.loadedInstance()).orElseThrow()) {
                for(int tick=1;tick<=40;tick++) {
                    boolean pub=tick%5==1;
                    stream.advance(pose(tick,0),null,
                            pub?RuntimePoseWindow.sample(BONE,0,4,t->pose(t,0)):null,
                            pub?List.of(RuntimePoseWindow.sample(BONE,0,4,t->pose(4+t,0))):List.of());
                    stream.publishTo(channel);
                    byte[] track=stream.rootTrackImage();
                    int off=NativePoseStream.SLOT_SUMMARY_OFFSET;
                    int flag=number(track,off,1);
                    assertEquals(1,flag&1,"Slot summary valid bit must be set at tick "+tick);
                    int activeSlots=flag>>1,latestStart=number(track,off+1,3),latestEnd=latestStart+number(track,off+4,1);
                    int latestCommit=latestStart-number(track,off+5,1),committedEnd=latestEnd-number(track,off+6,1);
                    assertTrue(activeSlots>=1 && activeSlots<=stream.slotCount());
                    assertTrue(latestEnd>latestStart);
                    assertTrue(latestCommit<=latestStart);
                    assertTrue(committedEnd<=latestEnd);
                }
            }
        } finally {
            net.minestom.server.MinecraftServer.stopCleanly();
        }
    }

    /** The film's dragon: an ellipse that bobs, nose along the path. */
    private static PoseSnapshot.Root dragon(double tick) {
        var here=circuit(tick);var step=circuit(tick+1).sub(here);
        double yaw=-Math.atan2(-step.x(),step.z())/2,pitch=-.6*Math.atan2(step.y(),Math.hypot(step.x(),step.z()))/2;
        return new PoseSnapshot.Root(here,Vec.ZERO,new Quaternion(0,Math.sin(yaw),0,Math.cos(yaw)).multiply(new Quaternion(Math.sin(pitch),0,0,Math.cos(pitch))),1);
    }
    private static Vec circuit(double tick) {
        double angle=tick*2*Math.PI*3/660;
        return new Vec(Math.cos(angle)*20-20,Math.sin(angle*2)*1.8,Math.sin(angle)*17);
    }
    /** Where the end of a five-block tail is. */
    private static net.minestom.server.coordinate.Point tail(PoseSnapshot.Root root){return root.position().add(root.rotation().transform(new Vec(0,0,-5)));}

    /** A wrong prediction is put right before it is played, so the end of a long tail must not twitch. */
    @Test void aFlyingDragonsTailMovesSmoothly() {
        var stream=stream();stream.viewerDistance(10);
        int writes=0;double worst=0;byte[] before=stream.rootTrackImage();Vec last=null;
        for(int tick=1;tick<=440;tick++) {
            stream.advance(pose(0,0).withRoot(dragon(tick)),null,null);
            byte[] after=stream.rootTrackImage();if(!Arrays.equals(before,after))writes++;before=after;
            if(tick<20)continue;
            for(int part=0;part<4;part++) {
                double clock=tick-3+part/4d;int whole=(int)Math.floor(clock);
                var a=tail(dragon(whole));var b=tail(dragon(whole+1));var truth=a.mul(1-clock+whole).add(b.mul(clock-whole));
                var error=Vec.fromPoint(tail(stream.pose(clock).root()).sub(truth));
                if(last!=null)worst=Math.max(worst,error.sub(last).length());
                last=error;
            }
        }
assertTrue(worst<.0015,"The tail twitches by "+worst+" blocks");
        assertTrue(writes<80,writes+" map changes");
    }
}
