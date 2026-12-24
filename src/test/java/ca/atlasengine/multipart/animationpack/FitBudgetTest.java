package ca.atlasengine.multipart.animationpack;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FitBudgetTest {
    /** Every world counts its own ticks; models of two worlds updating in turn must share one budget. */
    @Test void worldsWithDifferentTickCountsShareOneBudget() throws Exception {
        Object first=new Object(),second=new Object();
        Thread.sleep(300); // Let go of whichever world an earlier test left in charge.
        RuntimePosePredictor.beginTickBudget(first,100);long before=RuntimePosePredictor.spentThisTick();
        assertEquals(0,before);
        for(int model=0;model<4;model++) {
            RuntimePosePredictor.beginTickBudget(first,100);RuntimePosePredictor.spendFit(1000);
            RuntimePosePredictor.beginTickBudget(second,7);RuntimePosePredictor.spendFit(1000);
        }
        assertEquals(8000,RuntimePosePredictor.spentThisTick());
        RuntimePosePredictor.beginTickBudget(first,101);
        assertEquals(0,RuntimePosePredictor.spentThisTick(),"The next tick starts a new budget");
        // When the first world stops, the other one takes over.
        RuntimePosePredictor.spendFit(1000);Thread.sleep(300);
        RuntimePosePredictor.beginTickBudget(second,8);
        assertEquals(0,RuntimePosePredictor.spentThisTick());
    }

    private static final long MS=1_000_000,SECOND=1000*MS;
    /** A server that is still warming up, or busy for a moment, must not leave a boss without knots for days. */
    @Test void oneSlowStartDoesNotShutAModelOff() {
        var cost=new RuntimePosePredictor.KnotCost(0);
        assertTrue(cost.measurable(0));
        cost.begin(0);cost.end(80*MS);assertFalse(cost.shutOff());
        assertFalse(cost.measurable(SECOND/2),"One try a second");assertTrue(cost.measurable(SECOND));
        cost.begin(SECOND);cost.end(20*MS);assertFalse(cost.shutOff(),"The first one was cold and does not count");
        cost.begin(2*SECOND);cost.end(4*MS);
        assertTrue(cost.affordable());assertFalse(cost.shutOff());
        cost.begin(3*SECOND);cost.end(30*MS);assertTrue(cost.affordable(),"A pause does not make it too slow");
    }
    @Test void aModelThatWasShutOffIsTriedAgainEveryMinute() {
        var cost=new RuntimePosePredictor.KnotCost(0);
        for(int at=0;at<3;at++){assertFalse(cost.shutOff());cost.begin(at*SECOND);cost.end(20*MS);}
        assertTrue(cost.shutOff());
        assertFalse(cost.measurable(61*SECOND));assertTrue(cost.measurable(62*SECOND));
        cost.begin(62*SECOND);cost.end(20*MS);
        assertTrue(cost.shutOff(),"Still too slow");assertFalse(cost.measurable(121*SECOND));assertTrue(cost.measurable(122*SECOND));
        cost.begin(122*SECOND);cost.end(5*MS);
        assertFalse(cost.shutOff());assertTrue(cost.affordable());
    }
}
