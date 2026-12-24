package ca.atlasengine.multipart.animations;

import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Vec;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Blockbench-faithful keyframe interpolation for a single animation channel (rotation / translation /
 * scale), evaluated per component. Supports:
 * <ul>
 *   <li><b>step</b> – hold the start keyframe value until the next keyframe,</li>
 *   <li><b>linear</b> – straight lerp between the two bracketing keyframes,</li>
 *   <li><b>catmullrom</b> ("smooth") – uniform Catmull-Rom through the 4-keyframe neighbourhood,
 *       clamped at the ends. A segment is smooth if <i>either</i> of its endpoint keyframes is
 *       catmullrom (matches Blockbench and the reference renderer),</li>
 *   <li><b>bezier</b> – exact per-axis cubic Bezier solved via safeguarded Newton-Raphson with
 *       bisection fallback when tangent handles are present (falling back to linear if absent).</li>
 * </ul>
 * Rotations are interpolated on their Euler components exactly like Blockbench – no quaternion
 * slerp – so multi-turn spins and eased rotations match the editor.
 */
@org.jetbrains.annotations.ApiStatus.Internal
public class Interpolator {

    static Point interpolateRotation(double time, LinkedHashMap<Double, BoneAnimationImpl.PointInterpolation> transform, double animationTime) {
        return interpolate(time, transform, Vec.ZERO, Map.of());
    }

    public static Point interpolateTranslation(double time, LinkedHashMap<Double, BoneAnimationImpl.PointInterpolation> transform, double animationTime) {
        return interpolate(time, transform, Vec.ZERO, Map.of());
    }

    public static Point interpolateScale(double time, LinkedHashMap<Double, BoneAnimationImpl.PointInterpolation> transform, double animationTime) {
        return interpolate(time, transform, Vec.ONE, Map.of());
    }

    static Point interpolate(double time, double[] times, BoneAnimationImpl.PointInterpolation[] points, Point fallback) {
        return interpolate(time, times, points, fallback, Map.of());
    }

    static Point interpolate(double time, double[] times, BoneAnimationImpl.PointInterpolation[] points, Point fallback,
                             Map<String, Double> variables) {
        int n = times.length;
        if (n == 0) return fallback;
        if (time <= times[0]) return points[0].p().evaluate(time, Map.of(), variables).asVec();
        if (time >= times[n - 1]) return points[n - 1].p().evaluate(time, Map.of(), variables).asVec();

        // Binary search for segment [i, i+1] with times[i] <= time < times[i+1].
        int lo = 0, hi = n - 2;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (times[mid] <= time) lo = mid;
            else hi = mid - 1;
        }
        int i = lo;
        BoneAnimationImpl.PointInterpolation a = points[i];
        BoneAnimationImpl.PointInterpolation b = points[i + 1];
        double ta = times[i], tb = times[i + 1];
        double dt = tb - ta;
        double alpha = dt == 0 ? 0 : (time - ta) / dt;

        Vec start = a.post().evaluate(time, Map.of(), variables).asVec(); // value leaving keyframe i
        if ("step".equals(a.lerp())) return start;                        // hold the leaving value until next keyframe

        Vec end = b.p().evaluate(time, Map.of(), variables).asVec();      // value approaching keyframe i+1

        if (("bezier".equals(a.lerp()) || "bezier".equals(b.lerp())) && hasBezierHandles(a, b)) {
            return bezier(start, end, a, b, dt, alpha);
        }

        if (isSmooth(a.lerp()) || isSmooth(b.lerp())) {
            Vec before = points[Math.max(0, i - 1)].post().evaluate(time, Map.of(), variables).asVec();
            Vec after = points[Math.min(n - 1, i + 2)].p().evaluate(time, Map.of(), variables).asVec();
            return catmullRom(before, start, end, after, alpha);
        }
        return start.lerp(end, alpha);                                    // linear
    }

    private static Point interpolate(double time, LinkedHashMap<Double, BoneAnimationImpl.PointInterpolation> transform,
                                     Point fallback, Map<String, Double> variables) {
        int n = transform.size();
        if (n == 0) return fallback;
        double[] times = new double[n];
        BoneAnimationImpl.PointInterpolation[] points = new BoneAnimationImpl.PointInterpolation[n];
        int idx = 0;
        for (var entry : transform.entrySet()) {
            times[idx] = entry.getKey();
            points[idx] = entry.getValue();
            idx++;
        }
        return interpolate(time, times, points, fallback, variables);
    }

    private static boolean hasBezierHandles(BoneAnimationImpl.PointInterpolation a, BoneAnimationImpl.PointInterpolation b) {
        return a.bezierRightTime() != null || a.bezierRightValue() != null
                || b.bezierLeftTime() != null || b.bezierLeftValue() != null;
    }

    private static Vec bezier(Vec start, Vec end,
                              BoneAnimationImpl.PointInterpolation a, BoneAnimationImpl.PointInterpolation b,
                              double dt, double tau) {
        if (dt <= 0) return start;
        Vec rTime = a.bezierRightTime();
        Vec rVal = a.bezierRightValue();
        Vec lTime = b.bezierLeftTime();
        Vec lVal = b.bezierLeftValue();

        double x = evalBezierAxis(start.x(), end.x(), dt, tau,
                rTime != null ? rTime.x() : 0.0, rVal != null ? rVal.x() : 0.0,
                lTime != null ? lTime.x() : 0.0, lVal != null ? lVal.x() : 0.0);
        double y = evalBezierAxis(start.y(), end.y(), dt, tau,
                rTime != null ? rTime.y() : 0.0, rVal != null ? rVal.y() : 0.0,
                lTime != null ? lTime.y() : 0.0, lVal != null ? lVal.y() : 0.0);
        double z = evalBezierAxis(start.z(), end.z(), dt, tau,
                rTime != null ? rTime.z() : 0.0, rVal != null ? rVal.z() : 0.0,
                lTime != null ? lTime.z() : 0.0, lVal != null ? lVal.z() : 0.0);
        return new Vec(x, y, z);
    }

    /**
     * Evaluates a 1D cubic Bezier curve defined by endpoints {@code (0, v0)} and {@code (dt, v1)}
     * with relative handles {@code (dt1, dv1)} and {@code (dt2, dv2)} at normalized time {@code tau = (t - t0) / dt}.
     */
    static double evalBezierAxis(double v0, double v1, double dt, double tau,
                                 double dt1, double dv1, double dt2, double dv2) {
        if (tau <= 0.0) return v0;
        if (tau >= 1.0) return v1;

        // Clamp time handles within [0, dt] and [-dt, 0] (matches Blockbench) so X(u) is monotonic in [0, 1].
        double c1 = Math.clamp(dt1 / dt, 0.0, 1.0);
        double c2 = Math.clamp(1.0 + dt2 / dt, 0.0, 1.0);

        // Solve B_x(u) = 3(1-u)^2 u c1 + 3(1-u) u^2 c2 + u^3 = tau for u in [0, 1]
        // via safeguarded Newton-Raphson with bracketed bisection fallback.
        double ax = 3.0 * c1 - 3.0 * c2 + 1.0;
        double bx = -6.0 * c1 + 3.0 * c2;
        double cx = 3.0 * c1;

        double lo = 0.0, hi = 1.0;
        double u = tau;
        for (int iter = 0; iter < 32; iter++) {
            double x = ((ax * u + bx) * u + cx) * u;
            double err = x - tau;
            if (Math.abs(err) < 1e-11) break;
            if (err < 0.0) lo = u;
            else hi = u;

            double dx = (3.0 * ax * u + 2.0 * bx) * u + cx;
            double next;
            if (dx > 1e-12) {
                next = u - err / dx;
                if (next <= lo || next >= hi) {
                    next = 0.5 * (lo + hi);
                }
            } else {
                next = 0.5 * (lo + hi);
            }
            if (Math.abs(next - u) < 1e-12) {
                u = next;
                break;
            }
            u = next;
        }

        double om = 1.0 - u;
        double om2 = om * om;
        double u2 = u * u;
        double p1 = v0 + dv1;
        double p2 = v1 + dv2;
        return om2 * om * v0 + 3.0 * om2 * u * p1 + 3.0 * om * u2 * p2 + u2 * u * v1;
    }

    private static boolean isSmooth(String lerp) {
        return "catmullrom".equals(lerp);
    }

    /** Uniform Catmull-Rom through p1..p2 with neighbours p0,p3 (matches Blockbench / bbrender). */
    static Vec catmullRom(Vec p0, Vec p1, Vec p2, Vec p3, double t) {
        return new Vec(cr(p0.x(), p1.x(), p2.x(), p3.x(), t),
                       cr(p0.y(), p1.y(), p2.y(), p3.y(), t),
                       cr(p0.z(), p1.z(), p2.z(), p3.z(), t));
    }

    private static double cr(double p0, double p1, double p2, double p3, double t) {
        double t2 = t * t, t3 = t2 * t;
        return 0.5 * ((2 * p1)
                + (-p0 + p2) * t
                + (2 * p0 - 5 * p1 + 4 * p2 - p3) * t2
                + (-p0 + 3 * p1 - 3 * p2 + p3) * t3);
    }
}
