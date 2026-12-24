package ca.atlasengine.multipart.animationpack;

import net.minestom.server.coordinate.Vec;
import ca.atlasengine.multipart.model_bones.ModelBoneImpl.LocalPose;
import ca.atlasengine.multipart.model_bones.PoseSnapshot;
import ca.atlasengine.multipart.mql.ShaderExpression;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.function.DoubleFunction;
import java.util.function.IntToDoubleFunction;

import static ca.atlasengine.multipart.animationpack.CodecFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class NativePoseEncoderTest {
    /** The shader decodes what the server predicts, to the last digit. */
    private static void assertExact(RuntimePoseWindow window,List<RuntimePoseWindow.Bone> bones) {
        var motion=window.encode(PALETTE);
        for(int i=0;i<=24;i++) {
            double phase=Math.min(i/24d,1-1e-7);var pose=window.pose(phase*window.duration());
            for(int b=0;b<bones.size();b++)assertArrayEquals(channels(pose,bones.get(b).name()),decode(motion,b,phase),1e-8,"bone "+b+" at "+phase);
        }
    }
    private static RuntimePoseWindow linear(List<RuntimePoseWindow.Bone> bones,IntToDoubleFunction strength) {
        return RuntimePoseWindow.between(bones,0,pose(bones,0,strength),pose(bones,1,strength));
    }

    @Test void everySampleDirectoryDecodesToThePredictedPose() {
        record Case(int bones,IntToDoubleFunction strength,int format) {}
        for(var each:List.of(
                new Case(512,i->1,15),               // Neighbours moving alike are one range.
                new Case(1024,i->i==1023?1:0,19),    // Single bones far apart are points.
                new Case(256,i->i%4==0?1:0,19),
                new Case(256,i->i%3+1,23),           // Three motions shared by all bones.
                new Case(24,i->i+1,23))) {           // Every bone its own.
            var bones=bones(each.bones());var window=linear(bones,each.strength());
            assertEquals(each.format(),window.encode(PALETTE).format(),each.toString());
            assertExact(window,bones);
        }
        var curved=RuntimePoseWindow.sample(bones(18),0,3,t->pose(bones(18),Math.sin(t*.4),i->i%5));
        assertExact(curved,bones(18));
    }
    @Test void bonesAtRestTakeNoSpaceHoweverManyThereAre() {
        for(int count:List.of(1,65,RuntimePoseWindow.MAX_NATIVE_BONES))
            assertEquals(38,linear(bones(count),i->0).encode(PALETTE).end(),"Only the header and an empty directory");
    }
    @Test void knotsDecodeToThePredictedPoseWithAndWithoutAHeaderTable() {
        for(int count:List.of(2,40)) {
            var rig=new ArrayList<RuntimePoseWindow.Bone>();
            for(int b=0;b<count;b++)rig.add(new RuntimePoseWindow.Bone("b"+b,null,Vec.ZERO,List.of(new Vec(0,16,0))));
            DoubleFunction<PoseSnapshot> source=t->{
                var locals=new LinkedHashMap<String,LocalPose>();
                for(int b=0;b<count;b++) {
                    double strength=1+b/2,angle=(t<.37?t/.37:1-(t-.37)/.63)*strength*8;
                    locals.put("b"+b,new LocalPose(new Vec(strength*.01,0,0),new Vec(0,0,angle),Vec.ONE,Vec.ZERO));
                }
                return PoseSnapshot.compose(locals,Map.of(),ROOT);
            };
            var window=RuntimePoseWindow.fitPiecewise(rig,source,List.of(.37-1e-7,.37,.37+1e-7),0).window();
            assertEquals(count==2?31:35,window.encode(PALETTE).format(),"A table only pays off for many bones");
            assertExact(window,rig);assertExact(window.stretched(4),rig);
        }
    }
    @Test void stepsDecodeToThePredictedPose() {
        DoubleFunction<PoseSnapshot> source=t->CodecFixtures.pose(t<.3?0:t<.7?.1:.2,0);
        var window=RuntimePoseWindow.fitStepped(BONE,source,List.of(.3-1e-7,.3,.3+1e-7,.7-1e-7,.7,.7+1e-7)).window();
        assertExact(window,BONE);
    }
    @Test void fractionalStepIsExactAtTheEventAndEncodesFirstRepresentablePostEventPhase() {
        double event=.16599999999999682;var step=NativePiecewiseChannel.stepped(new double[]{event},new int[]{1048576,1064960});
        assertEquals(0,step.evaluate(Math.nextDown(event)));assertEquals(1,step.evaluate(event));assertEquals(1,step.evaluate(Math.nextUp(event)));
        var list=new ArrayList<Byte>();step.encode(list,PALETTE);
        assertEquals(13,list.size());
        float threshold=Float.intBitsToFloat(number(bytes(list),5,5));
        assertTrue(threshold>=event);assertTrue(Math.nextDown(threshold)<event);
        for(float phase:new float[]{Math.nextDown(threshold),threshold,Math.nextUp(threshold)})assertEquals(phase>=event?1:0,step.evaluate(phase));
        assertNull(step.packedValues());assertSame(step,step.normalized());
    }
    @Test void everySampleModeDecodesAtItsRangeBoundaries() {
        var random=new Random(4637);var seen=new HashSet<Integer>();
        var cases=new ArrayList<>(List.of(new int[]{10000,10000,10000,10000},new int[]{10000,11005,11993,13000},new int[]{0,699050,1398101,2097151}));
        for(int i=0;i<30000;i++) {
            int a=10000+random.nextInt(2000000),d=10000+random.nextInt(2000000);
            int radius=switch(i%4){case 0->64;case 1->8192;case 2->500000;default->1;};
            int p=i%2==0?a:(2*a+d+1)/3,q=i%2==0?a:(a+2*d+1)/3;
            cases.add(new int[]{a,Math.clamp(p+random.nextInt(radius*2)-radius,0,2097151),Math.clamp(q+random.nextInt(radius*2)-radius,0,2097151),i%2==0?Math.clamp(a+random.nextInt(radius*2)-radius,0,2097151):d});
        }
        for(int first=0;first+9<=cases.size();first+=9) {
            int[][] channels=cases.subList(first,first+9).toArray(int[][]::new);
            var out=new ArrayList<Byte>();int modes=PackedNativeSamples.packBone(channels,out,PALETTE);
            boolean narrow=(modes&(1<<27))!=0;int offset=0;byte[] bytes=bytes(out);
            for(int c=0;c<9;c++) {
                int mode=modes>>>(c*3)&7;seen.add(mode);
                assertArrayEquals(channels[c],samples(bytes,offset,mode,narrow));offset+=sampleBytes(mode,narrow);
            }
            assertEquals(bytes.length,offset);
        }
        assertEquals(Set.of(1,2,3,4,5,6,7),seen);
    }
    @Test void motionThatFitsNoSlotIsRejected() {
        var window=linear(bones(128),i->i+1);
        assertThrows(UnsupportedOperationException.class,()->window.encode(PALETTE));
        assertFalse(window.fits(PALETTE,RuntimePoseTransport.SLOT_BYTES));
        assertEquals(Integer.MAX_VALUE,window.encodedLength(PALETTE,RuntimePoseTransport.SLOT_BYTES));
    }
    /** One program per bone needs a directory entry and a payload; samples of the same motion can be smaller. */
    @Test void aProgramDirectoryThatDoesNotFitLeavesTheSampleCodec() {
        var rig=new ArrayList<RuntimePoseWindow.Bone>();var compiled=new HashMap<String,ShaderExpression[]>();
        String source=".0001*math.sin(q.time*180)";
        for(int i=0;i<1024;i++) {
            rig.add(new RuntimePoseWindow.Bone("b"+i,null,Vec.ZERO,List.of(Vec.ONE)));
            var channels=new ShaderExpression[9];channels[3]=ShaderExpression.compile(source,0,1);compiled.put("b"+i,channels);
        }
        DoubleFunction<PoseSnapshot> sampler=t->{
            var locals=new HashMap<String,LocalPose>();
            for(var bone:rig)locals.put(bone.name(),new LocalPose(Vec.ZERO,new Vec(.0001*Math.sin(t/20*Math.PI),0,0),Vec.ONE,Vec.ZERO));
            return PoseSnapshot.compose(locals,Map.of(),ROOT);
        };
        var program=RuntimePoseWindow.expressionCandidate(rig,sampler,compiled,List.of(source),1).validated(sampler);
        assertFalse(program.window().fits(PALETTE,RuntimePoseTransport.SLOT_BYTES));
        assertTrue(RuntimePoseWindow.fit(rig,0,1,sampler).window().fits(PALETTE,RuntimePoseTransport.SLOT_BYTES));
    }
    @Test void encodingsAreCachedPerPalette() {
        var window=linear(bones(4),i->i+1);var first=window.encode(PALETTE);
        assertSame(first,window.atStart(23999).withRoot(new PoseSnapshot.Root(Vec.ONE,Vec.ZERO,ROOT.rotation(),2)).encode(PALETTE));
        byte[] flipped=new byte[128];for(int i=0;i<128;i++)flipped[i]=PALETTE[127-i];
        assertFalse(Arrays.equals(first.bytes(),window.encode(flipped).bytes()));
        assertArrayEquals(first.bytes(),window.encode(PALETTE).bytes());
    }
    private static byte[] bytes(List<Byte> list){byte[] bytes=new byte[list.size()];for(int i=0;i<bytes.length;i++)bytes[i]=list.get(i);return bytes;}
}
