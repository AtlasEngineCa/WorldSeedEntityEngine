package ca.atlasengine.multipart.animationpack;

import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Vec;

/** Bounded vanilla display targets. The map stream carries the pinned Z origin. */
final class NativeOrbitClock {
    static final int PERIOD=1024, RADIUS=4096;
    static final double STEP_BAND=1d/2048, PHASE_ERROR=1d/4096;
    private static final Point[] TARGETS=new Point[PERIOD];
    static {for(int i=0;i<PERIOD;i++){double angle=i*(2*Math.PI/PERIOD);TARGETS[i]=new Vec(RADIUS*Math.cos(angle),0,RADIUS*Math.sin(angle));}}
    static Point target(int sequence){return TARGETS[Math.floorMod(sequence,PERIOD)];}
    private NativeOrbitClock(){}
}
