package ca.atlasengine.multipart.animationpack;

import net.minestom.server.coordinate.Vec;
import ca.atlasengine.multipart.Quaternion;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class DisplayInterpolationBudgetTest {
    private static DisplayInterpolationBudget rigBudget() {
        return new DisplayInterpolationBudget(new RuntimePoseDefinition("test",1,List.of(
                new RuntimePoseWindow.Bone("arm",null,Vec.ZERO,List.of(new Vec(40,0,0))),
                new RuntimePoseWindow.Bone("hand","arm",new Vec(40,0,0),List.of(new Vec(44,0,0)))),
                Map.of("arm",Vec.ZERO,"hand",new Vec(40,0,0)),CodecFixtures.PALETTE,2,List.of(),4,6,1,16384,1152,null,0,List.of(),false),Set.of("arm","hand"));
    }
    private static Map<String,DisplayPose> pose(double angle) {
        float[] rotation=array(new Quaternion(new Vec(0,0,Math.toDegrees(angle)))),identity={0,0,0,1};
        return Map.of("arm",new DisplayPose(Vec.ZERO,identity,Vec.ONE,rotation),
                "hand",new DisplayPose(new Vec(10*Math.cos(angle),10*Math.sin(angle),0),identity,Vec.ONE,rotation));
    }
    private static Map<String,DisplayPose> mix(Map<String,DisplayPose> a,Map<String,DisplayPose> b,float t) {
        var result=new HashMap<String,DisplayPose>();
        a.forEach((name,p)->{var q=b.get(name);result.put(name,new DisplayPose(p.translation().mul(1-t).add(q.translation().mul(t)),
                blend(p.left(),q.left(),t),p.scale().mul(1-t).add(q.scale().mul(t)),blend(p.right(),q.right(),t)));});return result;
    }
    private static double gap(Map<String,DisplayPose> pose) {
        return point(pose.get("arm"),new Vec(10,0,0)).distance(point(pose.get("hand"),Vec.ZERO));
    }
    @Test void interruptedInterpolationRetainsItsErrorUntilAConsumedReset() {
        var cursor=rigBudget().cursor();
        var rendered=pose(0);
        int resetAge=-1;double worst=0;
        for(int tick=0;tick<600;tick++) {
            var target=pose(tick*.035);
            boolean acknowledged=resetAge>=3;
            boolean resetting=cursor.resetting();int duration=cursor.advance(target,acknowledged);
            if(duration==0 && (!resetting || acknowledged))resetAge=0;
            // The vanilla restart rule: from the last rendered progress, not the packet before it.
            if(duration==1){rendered=mix(rendered,target,.4f);resetAge=-1;}
            else {rendered=target;resetAge++;}
            worst=Math.max(worst,gap(rendered));
        }
        assertTrue(worst<=RuntimePoseWindow.JOINT_LIMIT,worst+" exceeds joint budget");
    }
    @Test void slowMotionStillInterpolatesBetweenConsumedResets() {
        var cursor=rigBudget().cursor();int resetAge=-1,interpolated=0;
        for(int tick=0;tick<100;tick++) {
            boolean acknowledged=resetAge>=3,resetting=cursor.resetting();
            int duration=cursor.advance(pose(tick*.005),acknowledged);
            if(duration==0 && (!resetting || acknowledged))resetAge=0;
            if(duration==1){interpolated++;resetAge=-1;}else resetAge++;
        }
        assertTrue(interpolated>20,"Slow motion must retain useful interpolation");
    }
    @Test void resetIsNotCertifiedBySendingOrBySubsequentMotion() {
        var cursor=rigBudget().cursor();assertEquals(0,cursor.advance(pose(0),false));
        for(int i=1;i<20;i++)assertEquals(0,cursor.advance(pose(i*.2),false));
        assertEquals(0,cursor.advance(pose(4),true),"Old reset receipt cannot erase intervening factor travel");
        assertEquals(0,cursor.advance(pose(4),false));
        assertEquals(1,cursor.advance(pose(4),true));
        cursor.reset();assertEquals(0,cursor.advance(pose(4),false),"Handoff invalidates earlier interpolation state");
    }
    private static float[] array(Quaternion q){return new float[]{(float)q.x(),(float)q.y(),(float)q.z(),(float)q.w()};}
    private static float[] blend(float[] a,float[] b,float t){
        double dot=0;for(int i=0;i<4;i++)dot+=(double)a[i]*b[i];
        double sign=dot<0?-1:1,angle=Math.acos(Math.min(1,Math.abs(dot)));
        double x=1-t,y=t;if(angle>1e-5){x=Math.sin((1-t)*angle)/Math.sin(angle);y=Math.sin(t*angle)/Math.sin(angle);}
        float[] q=new float[4];for(int i=0;i<4;i++)q[i]=(float)(x*a[i]+y*sign*b[i]);return q;
    }
    private static Vec point(DisplayPose pose,Vec p){
        double[] m=reconstruct(pose);
        return new Vec(m[0]*p.x()+m[1]*p.y()+m[2]*p.z()+m[3],m[4]*p.x()+m[5]*p.y()+m[6]*p.z()+m[7],m[8]*p.x()+m[9]*p.y()+m[10]*p.z()+m[11]);
    }
    private static double[] reconstruct(DisplayPose pose) {
        float[] l=pose.left(),r=pose.right();
        var left=new Quaternion(l[0],l[1],l[2],l[3]);var right=new Quaternion(r[0],r[1],r[2],r[3]);
        double[] result=new double[12];
        for(int col=0;col<3;col++) {
            var p=left.transform(right.transform(new Vec(col==0?1:0,col==1?1:0,col==2?1:0)).mul(pose.scale()));
            result[col]=p.x();result[4+col]=p.y();result[8+col]=p.z();
        }
        result[3]=pose.translation().x();result[7]=pose.translation().y();result[11]=pose.translation().z();return result;
    }
}
