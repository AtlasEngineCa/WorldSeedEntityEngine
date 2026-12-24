package ca.atlasengine.multipart.performance;

import org.junit.jupiter.api.Test;

import java.util.Collection;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The playback scenarios with no curve fitted on the tick thread: each comes from a worker, in time
 * for the next tick, later than the model could use it, or not at all. A model must play what was
 * animated all the same. The reports are in build/gpu-playback-fidelity-workers-*.txt.
 */
class GpuPlaybackWorkersTest {
    private static Collection<?> predictorSet(String name) throws Exception {
        var set=Class.forName("ca.atlasengine.multipart.animationpack.RuntimePosePredictor").getDeclaredField(name);
        set.setAccessible(true);return (Collection<?>)set.get(null);
    }
    /** Threads that fit while the tick goes on, as on a server; which curves are ready in time differs every run. */
    @Test void fitsRunningWhileTheTickGoesOn() throws Exception {
        var hook=Class.forName("ca.atlasengine.multipart.animationpack.RuntimePosePredictor").getDeclaredMethod("fitOn",java.util.concurrent.Executor.class);hook.setAccessible(true);
        var failed=predictorSet("FAILED");failed.clear();predictorSet("REQUESTED").clear();
        var ran=new java.util.concurrent.atomic.LongAdder();
        GpuPlaybackFidelity.Workers.install(new GpuPlaybackFidelity.Workers(1,false));
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            hook.invoke(null,(java.util.concurrent.Executor)fit->pool.execute(()->{fit.run();ran.increment();}));
            GpuPlaybackFidelity.theDelayedClockPlaysWhatWasAnimated("workers-parallel",0,1,GpuPlaybackWorkersTest::wanted);
        } finally {GpuPlaybackFidelity.Workers.install(null);GpuPlaybackFidelity.denyFits(false);}
        assertTrue(ran.sum()>0,"No fit reached a worker");
        assertEquals("[]",failed.toString(),"Fits that broke off with an error");
    }
    private static boolean wanted(String name) {
        return name.startsWith("golem") || name.startsWith("fighter") || name.startsWith("boss moves interrupt") || name.startsWith("clip switch")
                || name.startsWith("pause and resume") || name.startsWith("circle") || name.startsWith("large move") || name.startsWith("maps gravewarden moves");
    }
    /** Share of the ticks that were sent with a fitted curve. */
    private static double play(String title,int ticksLate,boolean failing) throws Exception {
        var workers=new GpuPlaybackFidelity.Workers(ticksLate,failing);
        var requested=predictorSet("REQUESTED");var failed=predictorSet("FAILED");requested.clear();failed.clear();
        GpuPlaybackFidelity.Workers.install(workers);
        try {
            GpuPlaybackFidelity.theDelayedClockPlaysWhatWasAnimated("workers-"+title,0,1,GpuPlaybackWorkersTest::wanted);
            assertTrue(workers.ran>0,"No fit reached a worker");
            // Those left are the ones still waiting when a scenario ended.
            assertTrue(requested.size()<=workers.dropped,"A finished or failed fit can never be asked for again");
            assertEquals(failing,!failed.isEmpty(),"Fits that broke off with an error: "+failed);
            return workers.curves/(double)(workers.curves+workers.observed);
        } finally {GpuPlaybackFidelity.Workers.install(null);GpuPlaybackFidelity.denyFits(false);}
    }
    @Test void curvesReadyForTheNextTick() throws Exception {
        // Not all of them: a new animation, or motion that needs a curve every tick, is asked for too late.
        double curves=play("in-time",1,false);assertTrue(curves>.5,"Only "+curves+" of the ticks had a curve");
    }
    @Test void curvesReadyLongAfterTheyWereNeeded() throws Exception {play("late",4,false);}
    @Test void aFailingWorkerOnlyCostsItsCurve() throws Exception {
        double curves=play("failing",1,true);assertTrue(curves>.3,"Only "+curves+" of the ticks had a curve");
    }
}
