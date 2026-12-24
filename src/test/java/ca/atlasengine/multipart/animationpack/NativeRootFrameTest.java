package ca.atlasengine.multipart.animationpack;

import net.minestom.server.coordinate.*;
import ca.atlasengine.multipart.Quaternion;
import ca.atlasengine.multipart.model_bones.PoseSnapshot;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class NativeRootFrameTest {
    private static final double SCALE=(double).7f;
    private static final Point ANCHOR=new Vec(10,2,-8);
    private static final List<Point> PROBES=List.of(Vec.ZERO,new Vec(20,4,-3),new Vec(-12,6,8));
    private static PoseSnapshot.Root root(Point position,Point pivot,double yaw,double pitch,double scale) {
        return new PoseSnapshot.Root(position,pivot,new Quaternion(new Vec(0,yaw,0)).multiply(new Quaternion(new Vec(pitch,0,0))),scale);
    }
    @Test void quantizedFramesMatchTheEngineRootTransformForTranslationYawPitchScaleAndPivot() {
        for(int tick=1;tick<=60;tick++) {
            var root=root(ANCHOR.add(12*Math.sin(tick*.07),3*Math.cos(tick*.11),-7*Math.sin(tick*.05)),new Vec(8,-4,3),-180+tick*7,tick*.8,SCALE*(.5+tick/60d));
            var ideal=NativeRootFrame.from(root,ANCHOR,SCALE);var frame=ideal.quantized(0);
            assertEquals(0,frame.translationExponent());
            for(var point:PROBES) {
                double error=frame.root(ANCHOR,SCALE).apply(point).distance(root.apply(point));
                assertTrue(error<.01,"tick "+tick+": "+error);
                assertTrue(error<=frame.errorBound(ideal,point.distance(Vec.ZERO)/4*SCALE)+1e-9,"The bound covers every point");
            }
        }
    }
    @Test void midpointUsesShortestQuaternionArcAndLinearTranslationAndScale() {
        var from=NativeRootFrame.from(root(ANCHOR,Vec.ZERO,-180,0,SCALE),ANCHOR,SCALE);
        var to=NativeRootFrame.from(root(ANCHOR.add(8,4,-2),Vec.ZERO,-90,0,SCALE*2),ANCHOR,SCALE);
        double component=-SCALE*1.5/Math.sqrt(2);
        Point expected=ANCHOR.add(4,2,-1).add(component,0,-component);
        assertTrue(expected.distance(NativeRootFrame.interpolate(from,to,.5).root(ANCHOR,SCALE).apply(new Vec(4,0,0)))<.001);
    }
    @Test void translationsUseTheSmallestRangeThatHoldsThem() {
        for(int exponent=0;exponent<=6;exponent++) {
            double limit=64<<exponent;int range=exponent;
            var inside=NativeRootFrame.from(root(ANCHOR.add(limit-1,0,0),Vec.ZERO,0,0,SCALE),ANCHOR,SCALE);
            assertEquals(exponent,inside.quantized(6).translationExponent());
            var outside=NativeRootFrame.from(root(ANCHOR.add(limit,0,0),Vec.ZERO,0,0,SCALE),ANCHOR,SCALE);
            assertThrows(NativeRootFrame.TranslationRange.class,()->outside.quantized(range));
        }
    }
    @Test void scalesThroughZeroHaveNoFrame() {
        var positive=NativeRootFrame.from(root(ANCHOR,Vec.ZERO,0,0,SCALE),ANCHOR,SCALE);
        var negative=NativeRootFrame.from(root(ANCHOR,Vec.ZERO,0,0,-SCALE),ANCHOR,SCALE);
        assertThrows(UnsupportedOperationException.class,()->NativeRootFrame.interpolate(positive,negative,.5));
        assertThrows(UnsupportedOperationException.class,()->NativeRootFrame.from(root(ANCHOR,Vec.ZERO,0,0,0),ANCHOR,SCALE));
    }
}
