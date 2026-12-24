package ca.atlasengine.multipart.animations;

import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Vec;

import java.util.Map;

@org.jetbrains.annotations.ApiStatus.Internal
public interface FrameProvider {
    /** Sources outside the bounded sampled grammar need an exact shader program. */
    default boolean requiresExactExpression(){return false;}
    default double predictionCachePhase(double phase){return phase;}

    Point RotationMul = new Vec(-1, -1, 1);
    Point TranslationMul = new Vec(-1, 1, 1);

    Point getFrame(int tick);
    default ca.atlasengine.multipart.mql.ShaderExpression[] shaderExpressions(int phase,int rate){return null;}

    /** Read an authored curve between ticks. Custom providers must opt in to fractional sampling. */
    default Point getFrame(double tick) {
        if (!Double.isFinite(tick)) throw new IllegalArgumentException("Non-finite animation tick");
        if (tick == Math.rint(tick) && tick >= Integer.MIN_VALUE && tick <= Integer.MAX_VALUE)
            return getFrame((int) tick);
        throw new UnsupportedOperationException("Frame provider does not support fractional sampling");
    }

    /** Read an authored curve with per-model Molang variables. */
    default Point getFrame(double tick, Map<String, Double> variables) {
        return getFrame(tick);
    }

    /** Literal immutable providers may opt in; custom and external-expression providers default out. */
    default boolean supportsPredictionCache() {return false;}

    /** Next authored boundary strictly after/before the supplied phase, or signed infinity. */
    default double nextFrameBoundary(double tick, boolean backward) {
        throw new UnsupportedOperationException("Frame provider does not expose curve boundaries");
    }
}
