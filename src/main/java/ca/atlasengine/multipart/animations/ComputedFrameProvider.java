package ca.atlasengine.multipart.animations;

import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Vec;
import ca.atlasengine.multipart.ModelLoader;

import java.util.LinkedHashMap;
import java.util.Map;

@org.jetbrains.annotations.ApiStatus.Internal
public class ComputedFrameProvider implements FrameProvider {
    private static final Point TRANSLATION_SCALE = TranslationMul.mul(0.25);

    private final BoneAnimationImpl.PointInterpolation first;
    private final ModelLoader.AnimationType type;
    private final int periodTicks;

    public ComputedFrameProvider(LinkedHashMap<Double, BoneAnimationImpl.PointInterpolation> transform, ModelLoader.AnimationType type, int length) {
        this.type = type;
        Double lowestKey = transform.keySet().stream().min(Double::compareTo).orElse(0.0);
        this.first = transform.get(lowestKey);
        this.periodTicks = first == null ? 1 : first.p().predictionPeriodTicks();
    }

    @Override
    public Point getFrame(int tick) {
        return getFrame((double) tick);
    }

    @Override
    public double predictionCachePhase(double phase) {
        return getClass() == ComputedFrameProvider.class && periodTicks > 0 ? phase - Math.floor(phase / periodTicks) * periodTicks : phase;
    }

    @Override
    public boolean requiresExactExpression() {
        return first != null && !first.p().supportsContinuousPrediction();
    }

    @Override
    public boolean supportsPredictionCache() {
        return getClass() == ComputedFrameProvider.class && (first == null || first.p().getClass() == ca.atlasengine.multipart.mql.MQLPoint.class
                && (first.p().supportsContinuousPrediction() || first.p().supportsShaderPrediction()));
    }

    @Override
    public ca.atlasengine.multipart.mql.ShaderExpression[] shaderExpressions(int phase, int rate) {
        if (first == null) return null;
        var result = first.p().shaderExpressions((int) predictionCachePhase(phase), rate);
        Point multiplier = switch (type) {
            case ROTATION -> RotationMul;
            case TRANSLATION -> TRANSLATION_SCALE;
            case SCALE -> Vec.ONE;
        };
        double[] m = {multiplier.x(), multiplier.y(), multiplier.z()};
        for (int i = 0; i < 3; i++) if (result[i] != null) result[i] = result[i].multiply(m[i]);
        return result;
    }

    @Override
    public Point getFrame(double tick) {
        return getFrame(tick, Map.of());
    }

    @Override
    public Point getFrame(double tick, Map<String, Double> variables) {
        if (!Double.isFinite(tick)) throw new IllegalArgumentException("Non-finite animation tick");
        if (first == null) return switch (type) {
            case TRANSLATION, ROTATION -> Vec.ZERO;
            case SCALE -> Vec.ONE;
        };

        double toInterpolate = tick * 0.05;
        var point = first.p().evaluate(toInterpolate, Map.of(), variables == null ? Map.of() : variables);

        if (type == ModelLoader.AnimationType.ROTATION) return point.mul(RotationMul);
        // Match GeoGenerator's 1/4 geometry space. ModelBonePartDisplay performs the remaining /4
        // block conversion, yielding the standard 16 Blockbench units per Minecraft block.
        if (type == ModelLoader.AnimationType.TRANSLATION) return point.mul(TRANSLATION_SCALE);
        return point;
    }

    @Override
    public double nextFrameBoundary(double tick, boolean backward) {
        if (first != null && !first.p().supportsContinuousPrediction() && !first.p().supportsShaderPrediction())
            throw new UnsupportedOperationException("Procedural expression has unknown continuity or external inputs");
        // Only a conservative deterministic time-expression subset reaches this path. A single
        // expression has no keyframe corners; the runtime fits and spatially validates every span.
        return backward ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
    }
}
