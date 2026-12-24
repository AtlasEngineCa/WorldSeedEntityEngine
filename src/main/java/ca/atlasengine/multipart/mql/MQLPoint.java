package ca.atlasengine.multipart.mql;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Vec;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class MQLPoint {
    private static final Logger LOGGER = System.getLogger(MQLPoint.class.getName());

    /** Literal coordinates have no time/query-dependent expression to bound. */
    public boolean isConstant() { return molangX == null && molangY == null && molangZ == null; }

    private boolean continuousPrediction = true;
    private final String[] shaderSources = new String[3];

    /** Zero means no proven short whole-tick period. */
    public int predictionPeriodTicks() {
        if (getClass() != MQLPoint.class) return 0;
        int period = 1;
        for (String source : shaderSources) if (source != null) period = ExpressionPeriod.combine(period, ExpressionPeriod.ticks(source));
        return period;
    }

    public ShaderExpression[] shaderExpressions(int phase, int rate) {
        double[] values = {x, y, z};
        var result = new ShaderExpression[3];
        for (int i = 0; i < 3; i++) {
            result[i] = shaderSources[i] == null ? ShaderExpression.constant(values[i]) : ShaderExpression.compile(shaderSources[i], phase, rate);
        }
        return result;
    }

    public boolean supportsContinuousPrediction() { return continuousPrediction; }

    public boolean supportsShaderPrediction() {
        for (String source : shaderSources) if (source != null && !ContinuousPrediction.supportsShader(source)) return false;
        return true;
    }

    public static final MQLPoint ZERO = new MQLPoint();
    MQLEvaluator molangX = null;
    MQLEvaluator molangY = null;
    MQLEvaluator molangZ = null;
    double x = 0;
    double y = 0;
    double z = 0;
    private final Vec constantVec;

    public MQLPoint() {
        x = 0;
        y = 0;
        z = 0;
        constantVec = Vec.ZERO;
    }

    public MQLPoint(double x_, double y_, double z_) {
        x = x_;
        y = y_;
        z = z_;
        constantVec = new Vec(x, y, z);
    }

    public MQLPoint(JsonObject json) {
        x = readAxis(0, json.get("x"), x);
        y = readAxis(1, json.get("y"), y);
        z = readAxis(2, json.get("z"), z);
        constantVec = isConstant() ? new Vec(x, y, z) : null;
    }

    public MQLPoint(JsonArray arr) {
        if (arr.size() < 3) {
            throw new IllegalArgumentException("MQLPoint array must have at least 3 elements, got " + arr.size());
        }
        x = readAxis(0, arr.get(0), x);
        y = readAxis(1, arr.get(1), y);
        z = readAxis(2, arr.get(2), z);
        constantVec = isConstant() ? new Vec(x, y, z) : null;
    }

    /**
     * Reads one axis: a number is returned as the literal value; anything else is compiled as Molang
     * (stored in that axis's evaluator) and the literal is left at {@code current}.
     */
    private double readAxis(int axis, JsonElement element, double current) {
        if (element == null || element.isJsonNull()) return current;
        try {
            double val = element.getAsDouble();
            return Double.isFinite(val) ? val : current;
        } catch (Exception ignored) {
            String src = element.getAsString();
            if (src == null || src.isBlank()) return current;
            MQLEvaluator molang = fromString(src);
            switch (axis) {
                case 0 -> molangX = molang;
                case 1 -> molangY = molang;
                default -> molangZ = molang;
            }
            shaderSources[axis] = src;
            continuousPrediction &= ContinuousPrediction.supports(src);
            return current;
        }
    }

    // Compile each expression once into a reusable, pure Molang evaluator (case handled inside Molang) and
    // cache by source so identical keyframe expressions across a model share one compiled tree.
    private static final Map<String, MQLEvaluator> COMPILE_CACHE = new ConcurrentHashMap<>();

    public static void clearCache() {
        COMPILE_CACHE.clear();
    }

    static MQLEvaluator fromString(String s) {
        if (s == null || s.isBlank()) return env -> 0;
        // key by the lower-cased source so case-only variants (Math./math., Query./query.) share one compiled tree
        return COMPILE_CACHE.computeIfAbsent(s.trim().toLowerCase(Locale.ROOT), Molang::compile);
    }

    /** Compile a standalone Molang expression using the shared compiled-expression cache. */
    public static MQLEvaluator compileExpression(String source) {
        return fromString(source);
    }

    public Point evaluate(double time) { return evaluate(time, Map.of(), Map.of()); }

    /** Per-evaluation query environment; compiled expressions never share mutable model inputs. */
    public Point evaluate(double time, Map<String, Double> queries) {
        return evaluate(time, queries, Map.of());
    }

    /** Per-evaluation query and variable environment; compiled expressions never share mutable model inputs. */
    public Point evaluate(double time, Map<String, Double> queries, Map<String, Double> variables) {
        if (constantVec != null) return constantVec;
        MQLData data = new MQLData();
        data.setQueries(queries);
        data.setVariables(variables);
        data.setTime(time);
        data.setLifeTime(time); // approximated by anim_time until a real life time is threaded through

        return new Vec(evaluateAxis(molangX, x, data), evaluateAxis(molangY, y, data), evaluateAxis(molangZ, z, data));
    }

    /** Evaluates an axis expression, falling back to the literal value when absent or failing. */
    private static double evaluateAxis(MQLEvaluator molang, double literal, MQLData data) {
        if (molang == null) return literal;
        try {
            double v = molang.evaluate(data);
            return Double.isFinite(v) ? v : literal;
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Failed to evaluate Molang expression, falling back to literal " + literal, e);
            return literal;
        }
    }

    @Override
    public String toString() {
        return "MQLPoint{" +
                "x=" + (shaderSources[0] != null ? shaderSources[0] : x) +
                ", y=" + (shaderSources[1] != null ? shaderSources[1] : y) +
                ", z=" + (shaderSources[2] != null ? shaderSources[2] : z) +
                '}';
    }
}
