package ca.atlasengine.multipart.animationpack;

import net.minestom.server.coordinate.Vec;
import ca.atlasengine.multipart.Quaternion;
import ca.atlasengine.multipart.model_bones.ModelBoneImpl.LocalPose;
import ca.atlasengine.multipart.model_bones.PoseSnapshot;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ObservedPoseCacheTest {
    private static final List<RuntimePoseWindow.Bone> BONES=List.of(new RuntimePoseWindow.Bone("root",null,Vec.ZERO,List.of(Vec.ZERO,new Vec(20,10,5))),new RuntimePoseWindow.Bone("tip","root",new Vec(0,12,0),List.of(new Vec(0,25,0),new Vec(4,20,2))));
    private static PoseSnapshot pose(double t,PoseSnapshot.Root root) {
        return PoseSnapshot.compose(Map.of("root",new LocalPose(new Vec(t*.127,0,0),new Vec(0,t*37.123,0),Vec.ONE,Vec.ZERO),"tip",new LocalPose(new Vec(.01*t,.02*t,0),new Vec(t*21.357,0,0),Vec.ONE,new Vec(0,12,0))),Map.of("tip","root"),root);
    }
    private static PoseSnapshot.Root root(double scale,Quaternion q){return new PoseSnapshot.Root(new Vec(7,3,-11),new Vec(2,1,4),q,scale);}
    @Test void identicalPairsReuseAcrossRootMotionAndKeepExactDecodedLocals() {
        var a=root(1,new Quaternion(0,0,0,1));var cache=new ObservedPoseCache(BONES);var first=cache.window(pose(0,a),pose(1,a));
        assertSame(first,cache.window(pose(0,a),pose(1,a)));
        for(double scale:new double[]{.7,-1,3}) {
            var b=root(scale,new Quaternion(new Vec(17,121,-32)));var cached=cache.window(pose(0,b),pose(1,b));var fresh=RuntimePoseWindow.between(BONES,0,pose(0,b),pose(1,b));
            assertArrayEquals(fresh.encode(CodecFixtures.PALETTE).bytes(),cached.encode(CodecFixtures.PALETTE).bytes());
            for(int i=0;i<=32;i++)for(var bone:BONES)for(var probe:bone.probes())
                assertEquals(fresh.pose(i/32d).worldPoint(bone.name(),probe),cached.pose(i/32d).worldPoint(bone.name(),probe));
        }
        assertNotSame(first,cache.window(pose(0,a),pose(.9,a)),"Changed received inputs must get a window of their own");
    }
    /** Refusing a bridge for its rounding error would show the change as a hard cut, which is worse. */
    @Test void aModelOfAnySizeOrRotationIsBridged() {
        var cache=new ObservedPoseCache(BONES);
        for(var r:List.of(root(0,new Quaternion(0,0,0,1)),root(1e9,new Quaternion(0,0,0,1)),root(1,new Quaternion(.1,.2,.3,.9)))) {
            var window=cache.window(pose(0,r),pose(1,r));assertEquals(r,window.root());
            assertArrayEquals(RuntimePoseWindow.between(BONES,0,pose(0,r),pose(1,r)).encode(CodecFixtures.PALETTE).bytes(),window.encode(CodecFixtures.PALETTE).bytes());
        }
    }
    @Test void oldPairsAreEvictedRatherThanRetainedWithoutBound() {
        var r=root(1,new Quaternion(0,0,0,1));var cache=new ObservedPoseCache(BONES);var a=pose(0,r);var b=pose(1,r);var first=cache.window(a,b);
        for(int i=1;i<=129;i++)cache.window(a,pose(1+i/1000d,r));
        var restored=cache.window(a,b);assertNotSame(first,restored);
        assertArrayEquals(first.encode(CodecFixtures.PALETTE).bytes(),restored.encode(CodecFixtures.PALETTE).bytes());
        cache.clear();assertNotSame(restored,cache.window(a,b));
    }
}
