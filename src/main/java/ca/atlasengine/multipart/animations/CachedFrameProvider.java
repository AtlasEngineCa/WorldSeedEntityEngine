package ca.atlasengine.multipart.animations;

import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Vec;
import ca.atlasengine.multipart.ModelLoader;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

@org.jetbrains.annotations.ApiStatus.Internal
public class CachedFrameProvider implements FrameProvider {
    private static final Point TRANSLATION_SCALE = TranslationMul.mul(0.25);

    private final Point[] interpolationCache;
    private final ModelLoader.AnimationType type;
    private final double[] keyTimes;
    private final BoneAnimationImpl.PointInterpolation[] keyPoints;
    private final int length;
    private final double[] boundaries;
    private final boolean literalKeyframes;
    private final boolean continuousKeyframes;

    public CachedFrameProvider(int length, LinkedHashMap<Double, BoneAnimationImpl.PointInterpolation> transform, ModelLoader.AnimationType type) {
        int n = transform.size();
        this.keyTimes = new double[n];
        this.keyPoints = new BoneAnimationImpl.PointInterpolation[n];
        this.boundaries = new double[n];
        boolean literal = true;
        boolean continuous = true;
        int idx = 0;
        for (var entry : transform.entrySet()) {
            double t = entry.getKey();
            BoneAnimationImpl.PointInterpolation pt = entry.getValue();
            this.keyTimes[idx] = t;
            this.keyPoints[idx] = pt;
            this.boundaries[idx] = t * 20.0;
            literal &= pt.p().isConstant() && pt.post().isConstant();
            continuous &= pt.p().supportsContinuousPrediction() && pt.post().supportsContinuousPrediction();
            idx++;
        }
        Arrays.sort(this.boundaries);
        this.length = length;
        this.literalKeyframes = literal;
        this.continuousKeyframes = continuous;
        this.type = type;
        this.interpolationCache = continuous ? calculateAllTransforms(length) : null;
    }

    private Point[] calculateAllTransforms(int ticks) {
        if (ticks < 0) return new Point[0];
        // animationTime is already in ticks (BoneAnimationImpl.length = length_seconds*20).
        // Playback only reads ticks 0..length, so cache exactly that range.
        Point[] frames = new Point[ticks + 1];
        for (int i = 0; i <= ticks; i++) {
            frames[i] = calculateTransform(i, Map.of());
        }
        return frames;
    }

    private Point calculateTransform(double tick, Map<String, Double> variables) {
        double toInterpolate = tick * 0.05;
        return switch (type) {
            case ROTATION -> Interpolator.interpolate(toInterpolate, keyTimes, keyPoints, Vec.ZERO, variables).mul(RotationMul);
            case SCALE -> Interpolator.interpolate(toInterpolate, keyTimes, keyPoints, Vec.ONE, variables);
            // GeoGenerator stores bones at 1/4 of the source Blockbench coordinates, then the
            // generated item model's display transform scales them back by 4. Animation keyframes
            // are still raw Blockbench coordinates, so convert them to that same 1/4 geometry
            // space here. ModelBonePartDisplay's /4 then converts both to Minecraft blocks:
            // source units * 1/4 / 4 = source units / 16.
            case TRANSLATION -> Interpolator.interpolate(toInterpolate, keyTimes, keyPoints, Vec.ZERO, variables).mul(TRANSLATION_SCALE);
        };
    }

    private Point identity() {
        return type == ModelLoader.AnimationType.SCALE ? Vec.ONE : Vec.ZERO;
    }

    @Override
    public Point getFrame(int tick) {
        if (tick < 0 || tick > length) return identity();
        if (interpolationCache != null) return interpolationCache[tick];
        return calculateTransform(tick, Map.of());
    }

    @Override
    public Point getFrame(double tick) {
        return getFrame(tick, Map.of());
    }

    @Override
    public Point getFrame(double tick, Map<String, Double> variables) {
        if (!Double.isFinite(tick)) throw new IllegalArgumentException("Non-finite animation tick");
        if (tick < 0 || tick > length) return identity();
        if (interpolationCache != null && tick == Math.rint(tick)) return interpolationCache[(int) tick];
        return calculateTransform(tick, variables == null ? Map.of() : variables);
    }

    @Override
    public boolean supportsPredictionCache() {
        // This whitelist contains only deterministic functions of the sampled animation
        // time. Repeating the same finite phase may reuse its validated fit; external
        // queries, random functions and unknown providers never enter this cache.
        return getClass() == CachedFrameProvider.class && continuousKeyframes;
    }

    @Override
    public double nextFrameBoundary(double tick, boolean backward) {
        if (!Double.isFinite(tick)) throw new IllegalArgumentException("Non-finite animation tick");
        if (!continuousKeyframes)
            throw new UnsupportedOperationException("MoLang keyframe expressions need a bounded interval predictor");
        // Expression keyframes that reach this point are smooth functions of time, so the only
        // corners are the keyframes themselves. Every fitted span is still validated spatially.
        if (backward) {
            for (int i = boundaries.length - 1; i >= 0; i--) if (boundaries[i] < tick) return boundaries[i];
            return Double.NEGATIVE_INFINITY;
        }
        for (double boundary : boundaries) if (boundary > tick) return boundary;
        return Double.POSITIVE_INFINITY;
    }
}
