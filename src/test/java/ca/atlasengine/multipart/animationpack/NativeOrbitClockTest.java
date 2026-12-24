package ca.atlasengine.multipart.animationpack;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class NativeOrbitClockTest {
    @Test void circularTargetsStayBoundedAndCrossTheWrapWithoutATeleport() {
        for(int i=0;i<2*NativeOrbitClock.PERIOD;i++) {
            var a=NativeOrbitClock.target(i);assertEquals(NativeOrbitClock.RADIUS,a.length(),1e-9);assertEquals(0,a.y());
            assertTrue(a.distance(NativeOrbitClock.target(i+1))<26);
            assertEquals(a,NativeOrbitClock.target(i+NativeOrbitClock.PERIOD));
        }
    }
}
