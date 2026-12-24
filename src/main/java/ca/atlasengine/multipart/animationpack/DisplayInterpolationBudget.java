package ca.atlasengine.multipart.animationpack;

import java.util.*;

/** Bounds deviation of vanilla T*L*S*R interpolation from the endpoint chord.
 * This assumes the preceding endpoint was consumed; network timing is a separate concern. */
final class DisplayInterpolationBudget {
    private final Map<String,Double> radii;
    DisplayInterpolationBudget(RuntimePoseDefinition definition,Set<String> renderedBones) {
        var result=new HashMap<String,Double>();
        for(var bone:definition.bones()) {
            if(!renderedBones.contains(bone.name()))continue;
            var offset=definition.offsets().get(bone.name());
            double radius=bone.pivot().distance(offset)/4;
            for(var probe:bone.probes())radius=Math.max(radius,probe.distance(offset)/4);
            // A parent's mesh need not contain the child's attachment pivot.
            for(var child:definition.bones())if(bone.name().equals(child.parent()))
                radius=Math.max(radius,child.pivot().distance(offset)/4);
            result.put(bone.name(),radius);
        }
        radii=Map.copyOf(result);
    }
    /** Per-viewer uncertainty. No assumption about frame rate or delivered interpolation progress.
     * A zero-duration reset stays pending until the client has consumed an entity tick. */
    final class Cursor {
        private record Bound(double angle,double scaleChange,double scale,double error) {}
        private Map<String,DisplayPose> previous=Map.of();
        private Map<String,Bound> bounds=Map.of();
        private boolean resetting;
        boolean resetting(){return resetting;}
        void reset(){previous=Map.of();bounds=Map.of();resetting=false;}
        int advance(Map<String,DisplayPose> target,boolean resetConsumed) {
            var next=new HashMap<String,Bound>();
            boolean valid=!previous.isEmpty();
            for(var entry:radii.entrySet()) {
                var a=previous.get(entry.getKey());var b=target.get(entry.getKey());
                var old=bounds.get(entry.getKey());
                if(a==null || b==null || old==null){valid=false;continue;}
                double travel=old.angle+angle(a.left(),b.left())+angle(a.right(),b.right());
                double scaleChange=old.scaleChange+maxAbs(a.scale().sub(b.scale()));
                double scale=Math.max(old.scale,maxAbs(b.scale()));
                // The actual start can be any partially rendered earlier target. Triangle
                // inequalities bound its factors; prior curvature error is retained too.
                double error=(resetting?0:old.error)+entry.getValue()*(travel*travel*scale+2*travel*scaleChange)/8;
                next.put(entry.getKey(),new Bound(travel,scaleChange,scale,error));
                if(!(error<=RuntimePoseWindow.JOINT_LIMIT/2))valid=false;
            }
            previous=target;
            if(resetting && !resetConsumed) {
                // All queued updates are instantaneous. Keep their factor travel because
                // the acknowledged reset may precede the latest sent zero-duration pose.
                next.replaceAll((name,b)->new Bound(b.angle,b.scaleChange,b.scale,0));
                bounds=next;return 0;
            }
            if(valid) {bounds=next;resetting=false;return 1;}
            next.clear();
            for(var entry:target.entrySet())next.put(entry.getKey(),new Bound(0,0,maxAbs(entry.getValue().scale()),0));
            bounds=next;resetting=true;return 0;
        }
    }
    Cursor cursor(){return new Cursor();}
    private static double maxAbs(net.minestom.server.coordinate.Point p) {
        return Math.max(Math.abs(p.x()),Math.max(Math.abs(p.y()),Math.abs(p.z())));
    }
    private static double angle(float[] a,float[] b) {
        double dot=0,aa=0,bb=0;
        for(int i=0;i<4;i++){dot+=(double)a[i]*b[i];aa+=(double)a[i]*a[i];bb+=(double)b[i]*b[i];}
        return 2*Math.acos(Math.min(1,Math.abs(dot)/Math.sqrt(aa*bb)));
    }
}
