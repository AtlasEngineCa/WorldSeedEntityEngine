package ca.atlasengine.multipart.animationpack;

import net.minestom.server.coordinate.*;
import ca.atlasengine.multipart.Quaternion;
import ca.atlasengine.multipart.model_bones.ModelBoneImpl.LocalPose;
import ca.atlasengine.multipart.model_bones.PoseSnapshot;
import ca.atlasengine.multipart.mql.ShaderExpression;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.function.DoubleFunction;

import static ca.atlasengine.multipart.animationpack.CodecFixtures.BONE;
import static ca.atlasengine.multipart.animationpack.CodecFixtures.single;
import static ca.atlasengine.multipart.animationpack.CodecFixtures.worst;
import static org.junit.jupiter.api.Assertions.*;

class RuntimePoseWindowTest {
    private static final PoseSnapshot.Root ROOT=new PoseSnapshot.Root(new Vec(10,2,-7),Vec.ZERO,new Quaternion(new Vec(21,34,-15)),.7);
    private static final Vec JOINT=new Vec(0,32,0),TIP=new Vec(8,64,8);
    private static final List<RuntimePoseWindow.Bone> RIG=List.of(
            new RuntimePoseWindow.Bone("arm",null,Vec.ZERO,List.of(Vec.ZERO,JOINT)),
            new RuntimePoseWindow.Bone("hand","arm",JOINT,List.of(new Vec(-8,32,-8),TIP)));
    private static PoseSnapshot sample(double armAngle,double handAngle,double translation) {
        return PoseSnapshot.compose(Map.of(
                "arm",new LocalPose(Vec.ZERO,new Vec(0,0,armAngle),Vec.ONE,Vec.ZERO),
                "hand",new LocalPose(new Vec(translation,0,0),new Vec(handAngle,0,0),Vec.ONE,JOINT)),Map.of("hand","arm"),ROOT);
    }
    private static final DoubleFunction<PoseSnapshot> CURVED=t->sample(90*Math.sin(t*.55),30*Math.sin(t*.8),.3*Math.sin(t));
    private static double gap(PoseSnapshot pose){return pose.worldPoint("arm",JOINT).distance(pose.worldPoint("hand",JOINT));}

    @Test void rigidLocalRotationPreservesJointThroughLargeUnwrappedSpins() {
        DoubleFunction<PoseSnapshot> source=t->sample(t*110,t*60,0);
        var fit=RuntimePoseWindow.fit(RIG,23997,8,source);
        assertEquals(8,fit.window().duration());assertEquals(23997,fit.window().start());
        // Off-grid probes exercise points not used to select the window.
        for(double t=.013;t<8;t+=.037) {
            var actual=fit.window().pose(t);
            assertEquals(0,source.apply(t).worldPoint("hand",TIP).distance(actual.worldPoint("hand",TIP)),.003);
            assertEquals(0,gap(actual),1e-10);
        }
    }
    @Test void curvedMotionShortensWindowsWithinTheLimits() {
        var fit=RuntimePoseWindow.fit(RIG,0,8,CURVED);
        assertTrue(fit.window().duration()<8);
        var finer=worst(RIG,fit.window(),CURVED,1000);
        assertTrue(finer.within(1),finer.toString());
        assertTrue(finer.joint()>0,"Authored child translations must participate in joint error");
    }
    @Test void rejectedSpansStopSamplingAtTheirFirstBadProbe() {
        var sampled=new HashSet<Double>();
        int accepted=RuntimePoseWindow.fit(RIG,0,8,t->{sampled.add(t);return CURVED.apply(t);}).window().duration();
        int exhaustive=0;for(int span=accepted;span<=8;span++)exhaustive+=span*16;
        assertTrue(sampled.size()<exhaustive/2,sampled.size()+" of "+exhaustive);
    }
    @Test void failsClosedWhenMotionCannotMeetTheContract() {
        assertThrows(UnsupportedOperationException.class,()->RuntimePoseWindow.fit(RIG,0,8,t->sample(100*Math.sin(t*70),0,0)));
        assertThrows(RuntimePoseWindow.FixedRange.class,()->RuntimePoseWindow.sample(RIG,0,1,t->sample(0,0,400)));
        var window=RuntimePoseWindow.sample(RIG,0,1,t->sample(0,0,0));
        assertThrows(IllegalArgumentException.class,()->window.pose(Double.NaN));
        assertThrows(IllegalArgumentException.class,()->window.pose(1.1));
    }
    @Test void radiusBoundContainsDeepAnimatedHierarchyAndParentSideJoints() {
        var random=new Random(8192);
        for(int example=0;example<12;example++) {
            var bones=new ArrayList<RuntimePoseWindow.Bone>();var parents=new HashMap<String,String>();
            for(int i=0;i<18;i++) {
                String name="b"+i,parent=i==0?null:"b"+(i-1);
                if(parent!=null)parents.put(name,parent);
                Point pivot=new Vec(i*2,10+i*3,i%3);
                bones.add(new RuntimePoseWindow.Bone(name,parent,pivot,List.of(pivot.add(3,-2,4),pivot.add(-2,4,-3))));
            }
            double phase=random.nextDouble()*6;
            var window=RuntimePoseWindow.sample(bones,0,1,t->{
                var locals=new LinkedHashMap<String,LocalPose>();
                for(int i=0;i<bones.size();i++) {
                    double x=t*(i+1)+phase;
                    locals.put("b"+i,new LocalPose(new Vec(Math.sin(x),Math.cos(x)*2,t*t),new Vec(110*x,90*t*t,-210*t),
                            new Vec(1+Math.sin(x)*.15,-.8-t*.1,1.1-t*.2),bones.get(i).pivot()));
                }
                return PoseSnapshot.compose(locals,parents,ROOT);
            });
            double bound=window.modelRadiusBound();
            assertEquals(bound,window.atStart(100).modelRadiusBound());
            for(int i=0;i<=257;i++) {
                var pose=window.pose(i/257d);
                for(var bone:bones) {
                    for(Point point:bone.probes())assertTrue(pose.modelPoint(bone.name(),point).length()<=bound);
                    if(bone.parent()!=null)assertTrue(pose.modelPoint(bone.parent(),bone.pivot()).length()<=bound);
                }
            }
        }
    }
    @Test void endpointsAreComparedInWorldSpace() {
        var expected=sample(20,30,0);var window=RuntimePoseWindow.sample(RIG,0,1,t->expected);
        assertTrue(window.matchesEndpoint(expected));
        assertFalse(window.matchesEndpoint(sample(20,30,8)));
        assertFalse(window.matchesEndpoint(expected.withRoot(new PoseSnapshot.Root(ROOT.position(),ROOT.pivot(),ROOT.rotation(),100000))),
                "A larger root scale enlarges the quantization error");
    }
    @Test void observedPosesKeepRigidJointsAndStopAtTheReceivedEndpoint() {
        DoubleFunction<PoseSnapshot> source=t->sample(130*t,-70*t,0);
        var window=RuntimePoseWindow.between(RIG,0,source.apply(0),source.apply(1));
        assertEquals(1,window.duration());
        assertTrue(worst(RIG,window,source,300).position()<.003);
        for(int i=0;i<=300;i++)assertEquals(0,gap(window.pose(i/300d)),1e-10);
    }
    @Test void sharpContinuousTurnKeepsChildConnectedAndTracksAuthoredPositions() {
        DoubleFunction<PoseSnapshot> source=t->sample(t<.37?t/.37*150:150-(t-.37)/.63*210,50*Math.sin(t*3),0);
        assertThrows(UnsupportedOperationException.class,()->RuntimePoseWindow.fit(RIG,0,1,source));
        var window=RuntimePoseWindow.fitPiecewise(RIG,source,List.of(.37-1e-7,.37,.37+1e-7),0).window();
        assertTrue(window.hasPiecewise());
        var error=worst(RIG,window,source,512);assertTrue(error.within(.5),error.toString());
        for(int i=0;i<=512;i++)assertEquals(0,gap(window.pose(i/512d)),1e-10);
        assertThrows(UnsupportedOperationException.class,()->RuntimePoseWindow.fitPiecewise(RIG,source,List.of(),System.nanoTime()-1),"Out of time");
    }
    @Test void midpointIsValidatedAgainstOriginalSourceAndLargeJumpsAreRejected() {
        for(double jump:new double[]{.1,1}) {
            DoubleFunction<PoseSnapshot> source=t->sample(0,0,t>=.166?jump:0);
            var stepped=RuntimePoseWindow.fitStepped(RIG,source,List.of(.166-1e-7,.166,.166+1e-7)).window();
            assertFalse(stepped.clockStepBand());
            if(jump==1){assertThrows(UnsupportedOperationException.class,()->stepped.validatedClockSteps(source));continue;}
            var fit=stepped.validatedClockSteps(source);
            assertTrue(fit.error().within(7d/8));assertTrue(fit.window().atStart(1023).withRoot(CodecFixtures.ROOT).clockStepBand());
            assertEquals(jump/2,fit.window().pose(.166).local("hand").translation().x(),1d/4096);
        }
        assertNull(RuntimePoseWindow.fit(RIG,0,1,t->sample(t,0,0)).window().validatedClockSteps(t->sample(t,0,0)),"Nothing steps");
    }
    @Test void programsAreNotLimitedByTheSampleRangeButMustDescribeTheSource() {
        String source="-q.anim_time*90*0.45";
        DoubleFunction<PoseSnapshot> sampler=t->single(new Vec(0,0,-(400+t)/20*40.5),CodecFixtures.ROOT);
        assertThrows(RuntimePoseWindow.FixedRange.class,()->RuntimePoseWindow.sample(BONE,0,1,sampler));
        var channels=new ShaderExpression[9];channels[2]=ShaderExpression.compile(source,400,1);
        var window=RuntimePoseWindow.expressionCandidate(BONE,sampler,Map.of("bone",channels),List.of(source),1).validated(sampler).window();
        assertTrue(window.hasExpressions());assertTrue(worst(BONE,window,sampler,256).position()<.001);
        var held=window.frozenBoundary(0);
        for(double at:List.of(.25,.5,1d))assertEquals(0,RuntimePoseWindow.spatialError(BONE,held.pose(0),held.pose(at)).position(),1e-9,"A held program does not run");
        // A missing or incorrect program cannot hide an unrepresentable pose.
        assertNull(RuntimePoseWindow.expressionCandidate(BONE,sampler,Map.of("bone",channels),List.of(),1));
        channels[2]=ShaderExpression.compile(source,0,1);
        assertNull(RuntimePoseWindow.expressionCandidate(BONE,sampler,Map.of("bone",channels),List.of(source),1).validated(sampler));
        channels[2]=ShaderExpression.compile(source,400,1);
        assertThrows(RuntimePoseWindow.FixedRange.class,()->RuntimePoseWindow.expressionCandidate(BONE,
                t->single(new Vec(1000,0,-(400+t)/20*40.5),CodecFixtures.ROOT),Map.of("bone",channels),List.of(source),1),"The other channels are samples");
    }
}
