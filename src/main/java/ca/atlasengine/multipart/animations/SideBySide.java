package ca.atlasengine.multipart.animations;

import ca.atlasengine.multipart.ModelRenderDriver;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Most of what a model costs in a tick is working out its pose and its curves, and no two models have
 * anything to do with each other there. So all models that are drawn at the end of this tick work that out at once,
 * on a few threads, before the first of them is drawn. The tick thread takes part and waits for the rest; whatever
 * changes a model or sends something still happens there, one model after the other, in the order it always had.
 */
final class SideBySide {
    /** Threads that share the work, the tick thread among them; one for all of it on the tick thread. */
    private static final int THREADS = ca.atlasengine.multipart.ConfigProblem.whole("wsee.gpu.poseThreads", 1, 0);
    /** Models a thread takes at a time: those that follow each other are often alike and share their curves. */
    private static final int CHUNK = 6;
    private static final ThreadPoolExecutor POOL = THREADS <= 1 ? null : pool();
    private static final System.Logger LOGGER = System.getLogger(SideBySide.class.getName());
    private static List<ModelRenderDriver> due = new ArrayList<>();

    private SideBySide() {}

    private static ThreadPoolExecutor pool() {
        var pool = new ThreadPoolExecutor(THREADS - 1, THREADS - 1, 10, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                Thread.ofPlatform().daemon().name("wsee-pose-", 0).factory());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    /** This model is drawn at the end of this tick. On the tick thread, as {@link #run}. */
    static void add(ModelRenderDriver model) { if (POOL != null) due.add(model); }

    /** Before the first of them is drawn; the others find nothing left to do. */
    static void run() {
        if (POOL == null || due.isEmpty()) return;
        List<ModelRenderDriver> models = due;
        due = new ArrayList<>(models.size());
        int helpers = Math.min(THREADS - 1, models.size() / CHUNK);
        var next = new AtomicInteger();
        var done = new CountDownLatch(helpers);
        Runnable work = () -> {
            for (int from; (from = next.getAndAdd(CHUNK)) < models.size(); )
                for (int i = from; i < Math.min(from + CHUNK, models.size()); i++)
                    try { models.get(i).prepareTick(); }
                    catch (Throwable failure) { LOGGER.log(System.Logger.Level.WARNING, "A model could not be prepared", failure); }
        };
        for (int i = 0; i < helpers; i++) POOL.execute(() -> { try { work.run(); } finally { done.countDown(); } });
        work.run();
        boolean interrupted = false;
        while (true) try { done.await(); break; } catch (InterruptedException e) { interrupted = true; }
        if (interrupted) Thread.currentThread().interrupt();
    }
}
