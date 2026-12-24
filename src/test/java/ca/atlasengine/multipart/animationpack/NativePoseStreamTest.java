package ca.atlasengine.multipart.animationpack;

import net.minestom.server.coordinate.*;
import ca.atlasengine.multipart.Quaternion;
import ca.atlasengine.multipart.model_bones.ModelBoneImpl.LocalPose;
import ca.atlasengine.multipart.model_bones.PoseSnapshot;
import ca.atlasengine.multipart.mql.ShaderExpression;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.function.DoubleFunction;

import static ca.atlasengine.multipart.animationpack.CodecFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/** Slot headers, slot sizes, and the changes of anchor and clock. */
class NativePoseStreamTest {
    private static PoseSnapshot.Root at(Point position){return new PoseSnapshot.Root(position,Vec.ZERO,ROOT.rotation(),1);}
    private static RuntimePoseWindow step(List<RuntimePoseWindow.Bone> bones,PoseSnapshot from,PoseSnapshot to) {
        return RuntimePoseWindow.between(bones,0,from,to.withRoot(from.root()));
    }
    private static void assertSameWorld(PoseSnapshot expected,PoseSnapshot actual,double tolerance) {
        for(String bone:expected.boneNames())for(var point:List.of(Vec.ZERO,Vec.ONE,new Vec(20,4,-3)))
            assertTrue(expected.worldPoint(bone,point).distance(actual.worldPoint(bone,point))<tolerance,bone);
    }

    @Test void headersHoldTheAnchorTheIdentityAndTheBound() {
        for(var position:List.of(new Vec(-1.25,-31.1234,.9999999),new Vec(-29999999.123456,-2048,29345678.375),new Vec(0,2047,-128.9999999))) {
            byte[] slot=stream(BONE,single(Vec.ZERO,at(position))).encode().getFirst();
            assertEquals(NativePoseStream.DENSE_SLOT_BYTES,slot.length);
            assertEquals(6,slot[0]);assertEquals(18,slot[1]);
            assertEquals(1,number(slot,7,1),"Duration");assertEquals(3,number(slot,8,1),"Orbit clock");
            assertEquals(0,number(slot,9,3),"Start");assertEquals(0,number(slot,20,3),"Generation");
            int end=number(slot,34,2);
            assertEquals(position.x(),number(slot,12,4)+((long)number(slot,16,1)<<28)-33554432L+number(slot,17,3)/1048576d,1e-6);
            assertEquals(position.y(),(number(slot,4,3)-1048576)/512d,1d/1024);
            assertEquals(position.z(),number(slot,end+48,4)-33554432+number(slot,end+52,3)/1048576d,1e-6);
            assertEquals(18,number(slot,31,1),"Ranges, bounded and dense");
            assertEquals(end+58,number(slot,32,2));
            for(int i=end+58;i<slot.length;i++)assertEquals(0,slot[i]);
        }
        for(var position:List.of(new Vec(0,-2049,0),new Vec(0,2048,0),new Vec(4e7,0,0),new Vec(0,0,-4e7),new Vec(0,0,Double.NaN)))
            assertThrows(RuntimeException.class,()->stream(BONE,single(Vec.ZERO,at(position))),position.toString());
    }
    @Test void theBoundInASlotEnclosesTheModel() {
        var bones=bones(18);var pose=pose(bones,3,i->i+1);
        byte[] slot=stream(bones,pose).encode().getFirst();
        double radius=number(slot,number(slot,32,2)-3,3)/256d;
        for(var bone:bones)for(var point:bone.probes())assertTrue(pose.worldPoint(bone.name(),point).length()<radius);
    }
    @Test void identitySurvivesRestartAndReanchor() {
        for(int id:List.of(0,1,127,128,16383)) {
            var stream=new NativePoseStream(definition(BONE,16384,1152,6,id,List.of()),pose(0,0),null);
            stream.advance(pose(1,0),step(BONE,pose(0,0),pose(1,0)),null);
            for(var next:List.of(stream,stream.restartHeld(),stream.reanchored(new Vec(16,0,0))))for(byte[] slot:next.encode()) {
                if(id==0){assertEquals(50,slot[2]);assertEquals(122,slot[3]);}
                else assertEquals(id,number(slot,2,2));
            }
        }
    }
    @Test void reanchoringPreservesRetainedWorldMotionAndSequence() {
        var stream=stream(BONE,pose(0,0));
        for(int i=1;i<=4;i++) {
            var to=single(new Vec(i,0,0),new PoseSnapshot.Root(new Vec(i*80,.125,i*12),Vec.ZERO,new Quaternion(new Vec(0,i*13,0)),1));
            stream.advance(to,step(BONE,stream.committed(),to),null);
        }
        var moved=stream.reanchored(new Vec(400.125,8,63.375));
        assertEquals(stream.sequence(),moved.sequence());assertEquals(stream.encode().size(),moved.encode().size());
        for(int i=0;i<=128;i++)assertSameWorld(stream.pose(i/32d),moved.pose(i/32d),.001);
        assertThrows(UnsupportedOperationException.class,()->stream.reanchored(new Vec(100000,0,0)));
        assertEquals(Vec.ZERO,stream.anchor());assertEquals(4,stream.sequence());
    }
    @Test void restartHoldsTheCommittedPoseAtEveryOldClock() {
        var stream=stream(BONE,pose(0,2));
        for(int i=1;i<=20;i++){var next=pose(i*.2,2+i*.1);stream.advance(next,step(BONE,stream.committed(),next),null);}
        var restart=stream.restartHeld();
        assertEquals(stream.anchor(),restart.anchor());assertEquals(0,restart.sequence());assertEquals(1,restart.encode().size());
        for(double clock:new double[]{0,.1,1,20,65535})assertSameWorld(stream.committed(),restart.pose(clock),.001);
    }
    @Test void rootsFarFromTheAnchorLosePrecisionNotCorrectness() {
        var stream=stream(BONE,pose(0,0));
        for(double distance:new double[]{63.99999,64,127.99999,128,191.875,255.99999,512,1024,2048,4090,-4090,-1024,-64,0}) {
            var current=single(Vec.ZERO,new PoseSnapshot.Root(new Vec(distance,.234567,-distance*.23),new Vec(8,-4,3),new Quaternion(new Vec(23,-137,0)),1.1));
            stream.advance(current,null,null);
            assertSameWorld(current,stream.pose(stream.sequence()),RuntimePoseWindow.POSITION_LIMIT/2);
            assertSameWorld(current,stream.restartHeld().pose(0),RuntimePoseWindow.POSITION_LIMIT/2);
        }
        var committed=stream.committed();int sequence=stream.sequence();
        for(var root:List.of(at(new Vec(4096,0,0)),new PoseSnapshot.Root(Vec.ZERO,Vec.ZERO,ROOT.rotation(),0)))
            assertThrows(UnsupportedOperationException.class,()->stream.advance(single(Vec.ZERO,root),null,null));
        assertSame(committed,stream.committed());assertEquals(sequence,stream.sequence());
    }
    @Test void thePacksTranslationRangeAppliesToTheFirstPoseToo() {
        var initial=single(Vec.ZERO,new PoseSnapshot.Root(Vec.ZERO,new Vec(500,0,0),new Quaternion(new Vec(0,90,0)),1));
        assertThrows(NativeRootFrame.TranslationRange.class,()->new NativePoseStream(definition(BONE,16384,1152,0,7,List.of()),initial,null));
        assertSameWorld(initial,stream(BONE,initial).pose(0),RuntimePoseWindow.POSITION_LIMIT/2);
    }
    /** Rounding a heading moves the far end of a large model by millimeters; a restart would round it the same way. */
    @Test void aLargeModelMovesAtEveryHeading() {
        var bones=List.of(new RuntimePoseWindow.Bone("bone",null,Vec.ZERO,List.of(new Vec(56,0,0))));
        for(double yaw=60;yaw<120;yaw+=.37) {
            var rotation=new Quaternion(new Vec(3.1,yaw,0));
            var from=PoseSnapshot.compose(Map.of("bone",new LocalPose(Vec.ZERO,Vec.ZERO,Vec.ONE,Vec.ZERO)),Map.of(),
                    new PoseSnapshot.Root(Vec.ZERO,Vec.ZERO,rotation,2.75));
            var to=PoseSnapshot.compose(Map.of("bone",new LocalPose(Vec.ZERO,Vec.ZERO,Vec.ONE,Vec.ZERO)),Map.of(),
                    new PoseSnapshot.Root(new Vec(0,1,0),Vec.ZERO,rotation,2.75));
            var stream=stream(bones,from);
            stream.advance(to,step(bones,from,to),null);
            assertSameWorld(to,stream.pose(stream.sequence()),RuntimePoseWindow.POSITION_LIMIT/2);
        }
    }
    @Test void aHeldPoseThatQuantizationWouldVisiblyMoveIsRejected() {
        var bones=List.of(new RuntimePoseWindow.Bone("bone",null,Vec.ZERO,List.of(new Vec(1000,0,0))));
        var source=PoseSnapshot.compose(Map.of("bone",new LocalPose(Vec.ZERO,new Vec(0,.001,0),Vec.ONE,Vec.ZERO)),Map.of(),
                new PoseSnapshot.Root(new Vec(10000,0,0),Vec.ZERO,ROOT.rotation(),20));
        var failure=assertThrows(UnsupportedOperationException.class,()->stream(bones,source));
        assertEquals("Held native pose exceeds spatial error budget",failure.getMessage());
    }
    /** Bone outputs beyond what a sample can hold work as long as a compiled program describes them. */
    @Test void programsHoldPosesBeyondTheSampleRange() {
        String source="-q.anim_time*90*0.45";
        var channels=new ShaderExpression[9];channels[2]=ShaderExpression.compile(source,400,1);
        DoubleFunction<PoseSnapshot> sampler=t->single(new Vec(0,0,-(400+t)/20*40.5),ROOT);
        var definition=definition(BONE,16384,1152,6,7,List.of(source));
        assertThrows(RuntimePoseWindow.FixedRange.class,()->new NativePoseStream(definition,sampler.apply(0),null));
        var window=RuntimePoseWindow.expressionCandidate(BONE,sampler,Map.of("bone",channels),List.of(source),1).validated(sampler).window();
        var stream=new NativePoseStream(definition,sampler.apply(0),window.frozenBoundary(0));
        stream.advance(sampler.apply(0),null,window);stream.advance(sampler.apply(1),null,null);
        for(var copy:List.of(stream,stream.restartHeld(),stream.reanchored(new Vec(32,0,0))))
            assertSameWorld(sampler.apply(1),copy.pose(copy.sequence()),.001);
        assertThrows(UnsupportedOperationException.class,()->new NativePoseStream(definition,sampler.apply(1),window.frozenBoundary(0)),"Held program of another pose");
    }
    @Test void aClockStepIsMarkedInItsSlot() {
        DoubleFunction<PoseSnapshot> source=t->pose(t>=.166?.1:0,0);
        var stepped=RuntimePoseWindow.fitStepped(BONE,source,List.of(.166-1e-7,.166,.166+1e-7)).window().validatedClockSteps(source).window();
        var stream=stream(BONE,source.apply(0));stream.advance(source.apply(0),null,stepped);
        assertEquals(4,number(stream.encode().getLast(),8,1));
        assertEquals(4,number(stream.reanchored(new Vec(16,0,0)).encode().getLast(),8,1));
        assertEquals(3,number(stream.restartHeld().encode().getFirst(),8,1));
    }

    @Test void aFullRingRejectsTheTickWithoutChangingWhatIsPublished() {
        var stream=stream(BONE,pose(0,0));
        var curves=new ArrayList<RuntimePoseWindow>();
        for(int i=0;i<20;i++)curves.add(RuntimePoseWindow.sample(BONE,0,1,t->pose(1,0)));
        stream.advance(pose(1,0),null,curves.getFirst(),curves.subList(0,5));
        var before=stream.encode();var committed=stream.committed();byte[] track=stream.rootTrackImage();
        assertThrows(NativePoseStream.HistoryPressure.class,()->stream.advance(pose(1,0),null,curves.getFirst(),curves));
        assertSame(committed,stream.committed());assertEquals(1,stream.sequence());assertArrayEquals(track,stream.rootTrackImage());
        assertEquals(before.size(),stream.encode().size());
        for(int i=0;i<before.size();i++)assertArrayEquals(before.get(i),stream.encode().get(i));
    }
    @Test void fiveSlotRootTrackWithCommittedFloorEscapesOneTickSaturation() {
        // The band of a quarter-map model: five slots of 512 bytes, the root track and one glow row.
        var stream=new NativePoseStream(definition(BONE,3968,512,4,1,List.of()),pose(0,0),null);
        assertEquals(5,stream.slotCount());
        // Fill all 5 slots with consecutive 1-tick observed windows (e.g. during fit-budget denial).
        for(int t=1;t<=5;t++){var next=pose(t,0);stream.advance(next,step(BONE,stream.committed(),next),null);}
        assertEquals(5,stream.encode().size());
        // With a committed floor of 4, past + ahead retires windows <= next - 4, leaving 3 + 2 = 5 slots.
        var next=pose(6,0);
        stream.advance(next,step(BONE,stream.committed(),next),RuntimePoseWindow.sample(BONE,0,8,u->pose(6+u,0)));
        assertEquals(6,stream.sequence());assertEquals(5,stream.encode().size());
    }
    @Test void aCurveTooLargeForADenseSlotMovesTheRingToFullSlots() {
        // Exactly 5 full slots (10,240 B), the root track (1,280 B) and one glow row.
        var bones=bones(18);var definition=definition(bones,11648,512,4,1,List.of());
        DoubleFunction<PoseSnapshot> source=t->pose(bones,1,i->Math.sin(t*.7+i)*4);
        var initial=pose(bones,0,i->0);var stream=new NativePoseStream(definition,initial,null);
        for(int t=1;t<=4;t++)stream.advance(initial,step(bones,initial,initial),null);
        assertTrue(stream.denseHistory());
        // Two windows that start at once need no room for a skipped slot zero: 3 retained + 2 fit.
        stream.advance(source.apply(5),step(bones,initial,initial),RuntimePoseWindow.sample(bones,0,6,u->source.apply(5+u)));
        assertFalse(stream.denseHistory());assertEquals(5,stream.slotCount());assertEquals(5,stream.sequence());
        for(byte[] slot:stream.encode())assertEquals(RuntimePoseTransport.SLOT_BYTES,slot.length);
        assertSameWorld(initial,stream.pose(3),.001);
        assertSameWorld(source.apply(7),stream.pose(7).withRoot(ROOT),RuntimePoseWindow.POSITION_LIMIT);
    }
    /** A 104-bone boss in a map-resident pack: 1,408-byte slots, in a band that also holds five full ones. */
    @Test void anInterruptedBossMovesToItsNewPoseInsteadOfCuttingToIt() {
        var bones=bones(104);var definition=definition(bones,12160,1408,4,1,List.of());
        var from=pose(bones,0,i->0);
        var to=PoseSnapshot.compose(bones.stream().collect(java.util.stream.Collectors.toMap(RuntimePoseWindow.Bone::name,b->
                new LocalPose(Vec.ZERO,new Vec(5+bones.indexOf(b)*.01,0,3+bones.indexOf(b)*.02),Vec.ONE,Vec.ZERO))),
                bones.stream().skip(1).collect(java.util.stream.Collectors.toMap(RuntimePoseWindow.Bone::name,RuntimePoseWindow.Bone::parent)),ROOT);
        var bridge=GpuPoseStreamer.bridge(definition,new ObservedPoseCache(bones),from,to);
        assertFalse(bridge.fits(PALETTE,1408),"This motion needs more than a dense slot");
        assertSameWorld(from,bridge.pose(0),.001);assertSameWorld(to,bridge.pose(1),.02);
        // The very first tick may need it, when it replaces every curve the ring holds.
        var stream=new NativePoseStream(definition,from,null);
        stream.advance(to,bridge,null);
        assertFalse(stream.denseHistory());assertSameWorld(from,stream.pose(0),.001);assertSameWorld(to,stream.pose(1),.02);
    }
    @Test void aCurveInterruptedOnTheNextTickLeavesRoomForItsBridge() {
        // A small rig's quarter map: five slots. An input changes every tick, as a head following a player does.
        var stream=new NativePoseStream(definition(BONE,3968,512,4,1,List.of()),pose(0,0),null);
        for(int t=1;t<=40;t++) {
            var next=pose(t%7,0);final double at=t%7;
            stream.advance(next,step(BONE,stream.committed(),next),RuntimePoseWindow.sample(BONE,0,8,u->pose(at+u*.1,0)));
            for(int tick=Math.max(0,t-3);tick<=t;tick++)assertSameWorld(pose(tick%7,0),stream.pose(tick),.001);
        }
    }
    @Test void aStoppedLoopKeepsOnlyTheCurvesTheClockStillPlays() {
        // Six slots. The loop's second curve is prefetched, so it skips slot zero and the loop spans three.
        // After it stops the clock's last ticks in it need just one of its curves, which leaves room for bridges.
        var stream=new NativePoseStream(definition(BONE,4480,512,4,1,List.of()),pose(0,0),null);
        assertEquals(6,stream.slotCount());
        for(int t=1;t<=4;t++)stream.advance(pose(0,0),step(BONE,pose(0,0),pose(0,0)),null);
        DoubleFunction<PoseSnapshot> wave=t->pose(Math.sin(t*Math.PI/8),0);
        stream.advancePeriodicLoop(pose(0,0),null,List.of(RuntimePoseWindow.sample(BONE,0,8,wave),RuntimePoseWindow.sample(BONE,0,8,t->wave.apply(8+t))),16);
        for(int t=6;t<=66;t++)stream.advance(wave.apply(t-5),null,null);
        for(int t=67;t<=85;t++) {
            var next=pose(5+t%3,0);stream.advance(next,step(BONE,stream.committed(),next),null);
            for(int tick=t-3;tick<=t;tick++)
                assertSameWorld(tick<=66?wave.apply(tick-5):pose(5+tick%3,0),stream.pose(tick),.01);
        }
    }
    /** A walk of five curves that repeats after 40 ticks. */
    private static final DoubleFunction<PoseSnapshot> WALK=t->pose(Math.sin(t*Math.PI/20),0);
    private static List<RuntimePoseWindow> walk() {
        var cycle=new ArrayList<RuntimePoseWindow>();
        for(int i=0;i<5;i++){int from=i*8;cycle.add(RuntimePoseWindow.sample(BONE,0,8,t->WALK.apply(from+t)));}
        return cycle;
    }
    @Test void anInterruptedLoopLeavesRoomForTheNextInterruption() {
        var stream=stream(BONE,pose(0,0));assertTrue(stream.slotCount()<=14);
        stream.advancePeriodicLoop(WALK.apply(0),null,walk(),40);
        for(int t=2;t<=6;t++)stream.advance(WALK.apply(t-1),null,null);
        // A swing starts, with all the curves after it, and is stopped three ticks later. The four curves
        // of the walk that nobody will see again must not take the room of the new ones.
        for(int t=7;t<=30;t++) {
            var next=pose(5+t%7,0);
            if(t%3==1) {
                var held=RuntimePoseWindow.sample(BONE,0,8,u->next);
                stream.advance(next,step(BONE,stream.committed(),next),held,List.of(held,held,held,held));
            } else stream.advance(next,step(BONE,stream.committed(),next),null);
            for(int tick=t-3;tick<=t;tick++)assertSameWorld(tick<=6?WALK.apply(tick-1):pose(5+tick%7,0),stream.pose(tick),.01);
        }
    }
    @Test void aCurveGivenUpBeforeALoopIsNotPlayedInIt() {
        net.minestom.server.MinecraftServer.init();
        try {
            var pool=new RuntimePoseTransport.Pool(List.of(new RuntimePoseTransport.Binding(811,"test:given-up")));
            try(var channel=pool.acquire(ca.atlasengine.multipart.performance.TestFixtures.loadedInstance()).orElseThrow()) {
                var stream=stream(BONE,pose(0,0));stream.publishTo(channel);
                var swing=RuntimePoseWindow.sample(BONE,0,8,u->pose(50,0));
                stream.advance(pose(50,0),null,swing,List.of(swing,swing,swing));stream.publishTo(channel);
                // The slots of the map still hold the swing when the walk begins in its place, also on a new carrier.
                stream=stream.reanchored(new Vec(4,0,-3));
                stream.advancePeriodicLoop(WALK.apply(0),step(BONE,pose(50,0),WALK.apply(0)),walk(),40);stream.publishTo(channel);
                for(int t=3;t<=100;t++) {
                    stream.advance(WALK.apply(t-2),null,null);stream.publishTo(channel);
                    assertSameWorld(WALK.apply(t-2),stream.pose(t),.01);
                }
            }
        } finally {net.minestom.server.MinecraftServer.stopCleanly();}
    }
    @Test void aFirstPoseTooLargeForADenseSlotStartsWithFullSlots() {
        var bones=bones(40);var pose=pose(bones,1,i->i+1);
        var stream=new NativePoseStream(definition(bones,11648+128,512,4,1,List.of()),pose,null);
        assertFalse(stream.denseHistory());assertSameWorld(pose,stream.pose(0),RuntimePoseWindow.POSITION_LIMIT/2);
    }
}
