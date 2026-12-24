package ca.atlasengine.multipart;

/**
 * Tuning for <a href="https://github.com/AtlasEngineCa/WorldSeedEntityEngine/blob/master/docs/gpu-animation.md">GPU
 * rendering</a>. The defaults suit most servers; every value can also be set with the JVM
 * property named on its setter, and a change applies to models from their next update.
 *
 * <pre>{@code
 * GpuSettings.setDetailDistance(48);        // keep small cubes visible further away
 * GpuSettings.setModelBytesPerSecond(0);    // no per-model bandwidth limit
 * }</pre>
 */
public final class GpuSettings {
    private static volatile double detailDistance = ConfigProblem.number("wsee.gpu.detailDistance", 24, 0);
    private static volatile double cullDistance = ConfigProblem.number("wsee.gpu.cullDistance", 8, 0);
    private static volatile double modelBytesPerSecond = ConfigProblem.number("wsee.gpu.modelBytesPerSecond", 8000, 0);
    private static volatile long fitBudgetMicros = ConfigProblem.whole("wsee.gpu.fitBudgetMicros", 12_000, 0, Long.MAX_VALUE);

    private static volatile int curveCacheSize = ConfigProblem.whole("wsee.gpu.curveCacheSize", 4096, 1);

    private GpuSettings() {}

    private static double finite(double value) {
        if (!Double.isFinite(value) || value < 0) throw new IllegalArgumentException("Expected a finite, nonnegative value");
        return value;
    }

    /** See {@link #setDetailDistance}. */
    public static double getDetailDistance() { return detailDistance; }

    /**
     * Blocks beyond which a model of scale 1 is drawn without its smallest faces, to save the
     * client vertices: the faces making up the last 3% of its surface beyond this distance,
     * the last 10% beyond twice this distance,
     * and the last 30% beyond three times this distance. The distance grows with the model's scale,
     * and the nearest viewer decides for all viewers. {@code 0} always draws every face.
     * Default 24; JVM property {@code wsee.gpu.detailDistance}.
     */
    public static void setDetailDistance(double blocks) { detailDistance = finite(blocks); }

    /** See {@link #setCullDistance}. */
    public static double getCullDistance() { return cullDistance; }

    /**
     * Blocks a model may move before its client-side culling box is centred on it again. A
     * smaller value lets clients skip models outside their view sooner, and rewrites a little
     * map data more often for fast movers. {@code 0} disables culling of GPU models; other
     * values are kept between 2 and 24. Default 8; JVM property {@code wsee.gpu.cullDistance}.
     */
    public static void setCullDistance(double blocks) { cullDistance = finite(blocks); }

    /** See {@link #setModelBytesPerSecond}. */
    public static double getModelBytesPerSecond() { return modelBytesPerSecond; }

    /**
     * Bytes of bone curves one model may send per second. Motion that would exceed it (fast,
     * detailed movement that needs a new curve every tick or two) is sent as longer, slightly
     * less exact curves instead. {@code 0} removes the limit. Default 8000; JVM property
     * {@code wsee.gpu.modelBytesPerSecond}.
     */
    public static void setModelBytesPerSecond(double bytes) { modelBytesPerSecond = finite(bytes); }

    /** See {@link #setFitBudgetMicros}. */
    public static long getFitBudgetMicros() { return fitBudgetMicros; }

    /**
     * Microseconds of each server tick that may be spent fitting animation curves, across all
     * models. A model that has to wait sends that tick as plain poses and is fitted on a later
     * tick. Models that get their first viewer may take as long again to start; the rest appear
     * on the following ticks. {@code 0} removes the limit. Default 12000; JVM property
     * {@code wsee.gpu.fitBudgetMicros}.
     */
    public static void setFitBudgetMicros(long micros) {
        if (micros < 0) throw new IllegalArgumentException("Expected a nonnegative value");
        fitBudgetMicros = micros;
    }

    /** See {@link #setCurveCacheSize}. */
    public static int getCurveCacheSize() { return curveCacheSize; }

    /**
     * How many fitted animation curves the server keeps to use again. Models that reach the same
     * point of the same animation share one curve. A server that shows the same scene over and
     * over, or large crowds on long clips, spends less time per tick with more curves.
     * <p>
     * Mind the memory: there are two caches of this size, and a curve of a model with some twenty
     * bones takes about 25 KB together with the poses it passes through. Full, the default takes
     * about 200 MB and 32768 about 1.6 GB; they fill up over hours, not in the first scene.
     * Default 4096; JVM property {@code wsee.gpu.curveCacheSize}.
     */
    public static void setCurveCacheSize(int curves) { curveCacheSize = curves(curves); }

    private static int curves(int value) {
        if (value < 1) throw new IllegalArgumentException("Expected at least one curve");
        return value;
    }
}
