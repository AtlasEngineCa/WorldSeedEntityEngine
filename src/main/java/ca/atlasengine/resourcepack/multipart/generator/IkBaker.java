package ca.atlasengine.resourcepack.multipart.generator;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Vec;
import ca.atlasengine.multipart.Quaternion;
import ca.atlasengine.multipart.animations.BoneAnimationImpl;
import ca.atlasengine.multipart.animations.Interpolator;

import java.util.*;

/**
 * Bakes Blockbench IK constraints ({@code type: "null_object"} elements with {@code ik_target} and
 * optional {@code ik_source}) into standard bone rotation keyframes in {@code model.animation.json}
 * at 20 Hz. Uses an exact analytic law-of-cosines solver for 2-bone chains, direct aim for 1-bone
 * chains, and FABRIK for 3+ bone chains so IK plays identically on both CPU and GPU with zero
 * runtime solver overhead.
 */
@org.jetbrains.annotations.ApiStatus.Internal
final class IkBaker {
    private static final double EPS = 1e-6;
    private static final int FABRIK_MAX_ITERS = 24;
    private static final double FABRIK_TOLERANCE = 1e-4;
    private static final Quaternion IDENTITY = new Quaternion(0, 0, 0, 1);

    private IkBaker() {}

    record Rig(Map<String, BoneNode> bonesByUuid, Map<String, NullObject> nullObjectsByUuid) {
        boolean hasIk() {
            return !nullObjectsByUuid.isEmpty();
        }
    }

    record BoneNode(String uuid, String name, String parentUuid, Vec origin, Vec restRotation) {}

    record NullObject(String uuid, String name, Vec restPosition, String ikTargetUuid, String ikSourceUuid) {}

    static Rig parseRig(JsonArray elements, JsonArray outliner, JsonArray groups) {
        Map<String, JsonObject> groupMap = new HashMap<>();
        if (groups != null) {
            for (JsonElement el : groups) {
                if (!el.isJsonObject()) continue;
                JsonObject g = el.getAsJsonObject();
                String uuid = getString(g, "uuid", null);
                if (uuid != null) groupMap.put(uuid, g);
            }
        }

        Map<String, BoneNode> bonesByUuid = new LinkedHashMap<>();
        if (outliner != null) {
            for (JsonElement el : outliner) {
                if (el.isJsonObject()) {
                    collectBones(el.getAsJsonObject(), groupMap, null, bonesByUuid);
                }
            }
        }

        Map<String, NullObject> nullObjects = new LinkedHashMap<>();
        if (elements != null) {
            for (JsonElement el : elements) {
                if (!el.isJsonObject()) continue;
                JsonObject obj = el.getAsJsonObject();
                if (!getBoolean(obj, "export", true)) continue;
                if (!"null_object".equals(getString(obj, "type", null))) continue;

                String uuid = getString(obj, "uuid", null);
                String ikTarget = getString(obj, "ik_target", null);
                if (uuid == null || ikTarget == null || ikTarget.isBlank()) continue;

                String name = getString(obj, "name", uuid);
                String ikSource = getString(obj, "ik_source", null);
                if (ikSource != null && ikSource.isBlank()) ikSource = null;

                Vec restPos = readVec(obj, "position");
                if (restPos == null) restPos = readVec(obj, "origin");
                if (restPos == null) restPos = Vec.ZERO;

                nullObjects.put(uuid, new NullObject(uuid, name, restPos, ikTarget, ikSource));
            }
        }

        return new Rig(bonesByUuid, nullObjects);
    }

    private static void collectBones(JsonObject obj, Map<String, JsonObject> groupMap, String parentUuid,
                                     Map<String, BoneNode> bonesByUuid) {
        JsonObject boneData = obj;
        String uuid = getString(obj, "uuid", null);
        if (uuid != null && getString(obj, "name", null) == null) {
            JsonObject group = groupMap.get(uuid);
            if (group != null) boneData = group;
        }
        if (!getBoolean(obj, "export", true) || !getBoolean(boneData, "export", true)) return;

        String effectiveUuid = uuid != null ? uuid : getString(boneData, "uuid", null);
        String name = getString(boneData, "name", effectiveUuid);
        Vec origin = readVec(boneData, "origin");
        if (origin == null) origin = Vec.ZERO;
        Vec rot = readVec(boneData, "rotation");
        if (rot == null) rot = Vec.ZERO;

        if (effectiveUuid != null && name != null) {
            bonesByUuid.put(effectiveUuid, new BoneNode(effectiveUuid, name, parentUuid, origin, rot));
        }

        JsonArray children = getArray(obj, "children");
        if (children != null) {
            for (JsonElement child : children) {
                if (child.isJsonObject()) {
                    collectBones(child.getAsJsonObject(), groupMap, effectiveUuid, bonesByUuid);
                }
            }
        }
    }

    /**
     * Bake any IK null-object animators in a single Blockbench animation into {@code bones} rotation channels.
     */
    static void bakeAnimation(Rig rig, JsonObject animators, double length, boolean legacyCoordinates, JsonObject outBones) {
        if (rig == null || !rig.hasIk() || animators == null) return;

        for (var entry : animators.entrySet()) {
            if (!entry.getValue().isJsonObject()) continue;
            JsonObject animator = entry.getValue().getAsJsonObject();

            NullObject nullObj = rig.nullObjectsByUuid().get(entry.getKey());
            if (nullObj == null && "null_object".equals(getString(animator, "type", null))) {
                String animName = getString(animator, "name", null);
                if (animName != null) {
                    for (NullObject candidate : rig.nullObjectsByUuid().values()) {
                        if (animName.equals(candidate.name())) {
                            nullObj = candidate;
                            break;
                        }
                    }
                }
            }
            if (nullObj == null) continue;

            JsonArray keyframes = getArray(animator, "keyframes");
            if (keyframes == null || keyframes.isEmpty()) continue;

            LinkedHashMap<Double, BoneAnimationImpl.PointInterpolation> posTrack = parseNullPositionTrack(keyframes, legacyCoordinates);
            if (posTrack == null || posTrack.isEmpty()) continue;

            List<BoneNode> chain = resolveChain(rig, nullObj);
            if (chain == null || chain.isEmpty()) continue;

            bakeChain(rig, nullObj, chain, posTrack, length, outBones);
        }
    }

    private static LinkedHashMap<Double, BoneAnimationImpl.PointInterpolation> parseNullPositionTrack(
            JsonArray keyframes, boolean legacyCoordinates) {
        JsonObject channelJson = new JsonObject();
        List<Map.Entry<Double, JsonObject>> entries = new ArrayList<>();

        for (JsonElement kfEl : keyframes) {
            if (!kfEl.isJsonObject()) continue;
            JsonObject kf = kfEl.getAsJsonObject();
            if (!"position".equals(getString(kf, "channel", null))) continue;
            Double time = getDouble(kf, "time");
            JsonArray dataPoints = getArray(kf, "data_points");
            if (time == null || dataPoints == null || dataPoints.isEmpty()) continue;

            JsonObject built = new JsonObject();
            built.add("post", legacyCoordinates ? mirrorX(dataPoints) : dataPoints.deepCopy());
            built.addProperty("lerp_mode", getString(kf, "interpolation", "linear"));
            AnimationGenerator.copyBezierHandles(kf, built, false, false);
            entries.add(Map.entry(time, built));
        }

        if (entries.isEmpty()) return null;
        entries.sort(Map.Entry.comparingByKey());
        for (var e : entries) {
            channelJson.add(e.getKey().toString(), e.getValue());
        }
        try {
            return BoneAnimationImpl.parseChannel(channelJson);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static JsonArray mirrorX(JsonArray points) {
        JsonArray res = new JsonArray();
        for (JsonElement el : points) {
            if (!el.isJsonObject()) {
                res.add(el.deepCopy());
                continue;
            }
            JsonObject obj = el.getAsJsonObject().deepCopy();
            if (obj.has("x") && obj.get("x").isJsonPrimitive() && obj.get("x").getAsJsonPrimitive().isNumber()) {
                obj.addProperty("x", -obj.get("x").getAsDouble());
            }
            res.add(obj);
        }
        return res;
    }

    /**
     * Resolves the chain from {@code ik_source} (root) down to {@code ik_target} (tip).
     */
    private static List<BoneNode> resolveChain(Rig rig, NullObject nullObj) {
        BoneNode target = rig.bonesByUuid().get(nullObj.ikTargetUuid());
        if (target == null) return null;

        List<BoneNode> reversed = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        BoneNode cur = target;
        boolean foundSource = false;

        while (cur != null && seen.add(cur.uuid())) {
            reversed.add(cur);
            if (nullObj.ikSourceUuid() != null && nullObj.ikSourceUuid().equals(cur.uuid())) {
                foundSource = true;
                break;
            }
            if (nullObj.ikSourceUuid() == null && reversed.size() >= 3) {
                // Default 2-bone chain (source -> mid -> target) when ik_source is omitted
                break;
            }
            cur = cur.parentUuid() != null ? rig.bonesByUuid().get(cur.parentUuid()) : null;
        }

        if (nullObj.ikSourceUuid() != null && !foundSource) {
            // ik_source wasn't an ancestor of ik_target; fall back to whatever ancestors exist up to 3 nodes
            if (reversed.size() > 3) {
                reversed = new ArrayList<>(reversed.subList(0, 3));
            }
        }

        Collections.reverse(reversed);
        return reversed;
    }

    private static void bakeChain(Rig rig, NullObject nullObj, List<BoneNode> chain,
                                  LinkedHashMap<Double, BoneAnimationImpl.PointInterpolation> posTrack,
                                  double length, JsonObject outBones) {
        // Build rest joint positions.
        // If null_object's rest position coincides with ik_target's origin, chain[0..n-2] rotate
        // so that chain[n-1]'s origin reaches the target. Otherwise append null_object's rest
        // position as a virtual tip so chain[0..n-1] all rotate.
        List<Vec> restJoints = new ArrayList<>(chain.size() + 1);
        for (BoneNode node : chain) restJoints.add(node.origin());
        BoneNode tipBone = chain.get(chain.size() - 1);
        boolean hasVirtualTip = restJoints.get(restJoints.size() - 1).distance(nullObj.restPosition()) > 1e-3;
        if (hasVirtualTip) {
            restJoints.add(nullObj.restPosition());
        }

        int numRotatingBones = restJoints.size() - 1;
        if (numRotatingBones <= 0) return;

        double[] lengths = new double[numRotatingBones];
        Vec[] restDirs = new Vec[numRotatingBones];
        for (int i = 0; i < numRotatingBones; i++) {
            Vec seg = restJoints.get(i + 1).sub(restJoints.get(i));
            double len = seg.length();
            if (len < EPS) return; // degenerate zero-length segment
            lengths[i] = len;
            restDirs[i] = seg.mul(1.0 / len);
        }

        // Compute ancestor world rotation above chain[0] (from rest rotations of ancestors).
        Quaternion ancestorRestQ = computeAncestorWorldRotation(rig, chain.get(0));

        // Preferred bend plane normal for 2-bone analytic IK (from rest pose or stable +X/+Z fallback).
        Vec restBendNormal = computeRestBendNormal(restJoints);

        // Determine sample timestamps at 20 Hz.
        List<Double> sampleTimes = buildSampleTimes(length);

        // Per-bone rotation keyframe maps.
        List<JsonObject> boneRotMaps = new ArrayList<>(numRotatingBones);
        for (int i = 0; i < numRotatingBones; i++) boneRotMaps.add(new JsonObject());

        Vec[] prevSolved = restJoints.toArray(new Vec[0]);
        Vec[] prevEulers = new Vec[numRotatingBones];

        for (double t : sampleTimes) {
            Point delta = Interpolator.interpolateTranslation(t, posTrack, length);
            Vec targetPos = nullObj.restPosition().add(delta.x(), delta.y(), delta.z());

            Vec[] solved;
            if (numRotatingBones == 1) {
                solved = solveOneBone(restJoints.get(0), lengths[0], targetPos);
            } else if (numRotatingBones == 2) {
                solved = solveTwoBone(restJoints.get(0), lengths[0], lengths[1], targetPos, restBendNormal);
            } else {
                solved = solveFabrik(prevSolved, restJoints.get(0), lengths, targetPos, restBendNormal);
            }
            prevSolved = solved;

            Quaternion parentWorldQ = ancestorRestQ;
            for (int i = 0; i < numRotatingBones; i++) {
                Vec desiredWorldDir = solved[i + 1].sub(solved[i]);
                double dLen = desiredWorldDir.length();
                if (dLen < EPS) continue;
                desiredWorldDir = desiredWorldDir.mul(1.0 / dLen);

                // Express desired direction in this bone's parent frame.
                Vec desiredInParent = conjugate(parentWorldQ).transform(desiredWorldDir).asVec();
                Vec restInParent = restDirs[i];

                Quaternion localTotalQ = fromToRotation(restInParent, desiredInParent);
                Point totalEulerPt = localTotalQ.toEuler();
                Vec totalEuler = new Vec(totalEulerPt.x(), totalEulerPt.y(), totalEulerPt.z());

                BoneNode bone = chain.get(i);
                Vec animEuler = totalEuler.sub(bone.restRotation());
                if (prevEulers[i] != null) {
                    animEuler = unwrapEuler(animEuler, prevEulers[i]);
                }
                prevEulers[i] = animEuler;

                // Emit into model.animation.json using runtime RotationMul (-1, -1, 1) inverse -> (-rx, -ry, rz).
                JsonObject pt = new JsonObject();
                pt.addProperty("x", round4(-animEuler.x()));
                pt.addProperty("y", round4(-animEuler.y()));
                pt.addProperty("z", round4(animEuler.z()));
                JsonArray postArr = new JsonArray();
                postArr.add(pt);

                JsonObject kfObj = new JsonObject();
                kfObj.add("post", postArr);
                kfObj.addProperty("lerp_mode", "linear");

                boneRotMaps.get(i).add(formatTime(t), kfObj);

                parentWorldQ = parentWorldQ.multiply(localTotalQ);
            }
        }

        // Write baked rotation channels into outBones (creating bone entry if absent).
        for (int i = 0; i < numRotatingBones; i++) {
            String boneName = chain.get(i).name();
            JsonObject boneOut = outBones.has(boneName) && outBones.get(boneName).isJsonObject()
                    ? outBones.get(boneName).getAsJsonObject()
                    : new JsonObject();
            boneOut.add("rotation", boneRotMaps.get(i));
            if (!boneOut.has("position")) boneOut.add("position", new JsonObject());
            if (!boneOut.has("scale")) boneOut.add("scale", new JsonObject());
            outBones.add(boneName, boneOut);
        }
    }

    private static List<Double> buildSampleTimes(double length) {
        List<Double> times = new ArrayList<>();
        if (length <= 0) {
            times.add(0.0);
            return times;
        }
        int steps = Math.max(1, (int) Math.round(length * 20.0));
        for (int s = 0; s <= steps; s++) {
            double t = Math.min(length, s * 0.05);
            if (times.isEmpty() || Math.abs(t - times.get(times.size() - 1)) > 1e-9) {
                times.add(t);
            }
        }
        if (Math.abs(times.get(times.size() - 1) - length) > 1e-6) {
            times.add(length);
        }
        return times;
    }

    private static Vec[] solveOneBone(Vec root, double l0, Vec target) {
        Vec dir = target.sub(root);
        double d = dir.length();
        Vec unit = d < EPS ? new Vec(0, -1, 0) : dir.mul(1.0 / d);
        return new Vec[]{root, root.add(unit.mul(l0))};
    }

    private static Vec[] solveTwoBone(Vec root, double l0, double l1, Vec target, Vec bendNormal) {
        Vec toTarget = target.sub(root);
        double dist = toTarget.length();
        Vec dir = dist < EPS ? new Vec(0, -1, 0) : toTarget.mul(1.0 / dist);

        double maxReach = l0 + l1 - 1e-5;
        double minReach = Math.abs(l0 - l1) + 1e-5;
        double clampedDist = Math.clamp(dist, minReach, maxReach);

        double cosAngle = Math.clamp((l0 * l0 + clampedDist * clampedDist - l1 * l1) / (2.0 * l0 * clampedDist), -1.0, 1.0);
        double sinAngle = Math.sqrt(Math.max(0.0, 1.0 - cosAngle * cosAngle));

        // Build perpendicular bend axis in the bend plane: perp = normalize(bendNormal x dir).
        Vec perp = cross(bendNormal, dir);
        if (perp.lengthSquared() < EPS * EPS) {
            Vec fallback = Math.abs(dir.x()) < 0.9 ? new Vec(1, 0, 0) : new Vec(0, 0, 1);
            perp = cross(fallback, dir);
        }
        perp = normalize(perp);

        Vec p1 = root.add(dir.mul(l0 * cosAngle)).add(perp.mul(l0 * sinAngle));
        Vec p2 = root.add(dir.mul(clampedDist));
        return new Vec[]{root, p1, p2};
    }

    private static Vec[] solveFabrik(Vec[] initial, Vec root, double[] lengths, Vec target, Vec bendNormal) {
        int n = initial.length;
        Vec[] p = Arrays.copyOf(initial, n);
        double totalLen = 0;
        for (double l : lengths) totalLen += l;

        Vec toTarget = target.sub(root);
        double dist = toTarget.length();
        if (dist >= totalLen - 1e-5) {
            Vec dir = dist < EPS ? new Vec(0, -1, 0) : toTarget.mul(1.0 / dist);
            p[0] = root;
            for (int i = 0; i < lengths.length; i++) {
                p[i + 1] = p[i].add(dir.mul(lengths[i]));
            }
            return p;
        }

        // If chain is nearly collinear with the target vector, add a tiny bend bias so FABRIK can fold cleanly.
        if (isCollinear(p, target)) {
            Vec dir = dist < EPS ? new Vec(0, -1, 0) : toTarget.mul(1.0 / dist);
            Vec perp = cross(bendNormal, dir);
            if (perp.lengthSquared() < EPS * EPS) {
                perp = cross(Math.abs(dir.x()) < 0.9 ? new Vec(1, 0, 0) : new Vec(0, 0, 1), dir);
            }
            perp = normalize(perp);
            for (int i = 1; i < n - 1; i++) {
                p[i] = p[i].add(perp.mul(1e-2));
            }
        }

        for (int iter = 0; iter < FABRIK_MAX_ITERS; iter++) {
            if (p[n - 1].distance(target) < FABRIK_TOLERANCE) break;

            // Forward reaching: tip -> root
            p[n - 1] = target;
            for (int i = n - 2; i >= 0; i--) {
                Vec diff = p[i].sub(p[i + 1]);
                double d = diff.length();
                Vec dir = d < EPS ? new Vec(0, 1, 0) : diff.mul(1.0 / d);
                p[i] = p[i + 1].add(dir.mul(lengths[i]));
            }

            // Backward reaching: root -> tip
            p[0] = root;
            for (int i = 0; i < n - 1; i++) {
                Vec diff = p[i + 1].sub(p[i]);
                double d = diff.length();
                Vec dir = d < EPS ? new Vec(0, -1, 0) : diff.mul(1.0 / d);
                p[i + 1] = p[i].add(dir.mul(lengths[i]));
            }
        }
        return p;
    }

    private static boolean isCollinear(Vec[] joints, Vec target) {
        Vec base = target.sub(joints[0]);
        double baseLen = base.length();
        if (baseLen < EPS) return true;
        Vec dir = base.mul(1.0 / baseLen);
        for (int i = 1; i < joints.length; i++) {
            Vec rel = joints[i].sub(joints[0]);
            if (cross(rel, dir).length() > 1e-3) return false;
        }
        return true;
    }

    private static Vec computeRestBendNormal(List<Vec> joints) {
        if (joints.size() >= 3) {
            Vec a = joints.get(1).sub(joints.get(0));
            Vec b = joints.get(joints.size() - 1).sub(joints.get(0));
            Vec n = cross(b, a);
            if (n.lengthSquared() > 1e-6) return normalize(n);
        }
        // Stable default bend normal (+X -> knees/elbows bend in Y-Z plane)
        Vec seg = joints.get(joints.size() - 1).sub(joints.get(0));
        Vec candidate = new Vec(1, 0, 0);
        if (cross(candidate, seg).lengthSquared() < 1e-6) candidate = new Vec(0, 0, 1);
        return candidate;
    }

    private static Quaternion computeAncestorWorldRotation(Rig rig, BoneNode chainRoot) {
        List<BoneNode> ancestors = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        String pid = chainRoot.parentUuid();
        while (pid != null && seen.add(pid)) {
            BoneNode p = rig.bonesByUuid().get(pid);
            if (p == null) break;
            ancestors.add(p);
            pid = p.parentUuid();
        }
        Quaternion q = IDENTITY;
        for (int i = ancestors.size() - 1; i >= 0; i--) {
            Vec rot = ancestors.get(i).restRotation();
            if (!rot.isZero()) q = q.multiply(new Quaternion(rot));
        }
        return q;
    }

    private static Quaternion conjugate(Quaternion q) {
        return new Quaternion(-q.x(), -q.y(), -q.z(), q.w());
    }

    /** Minimal-arc unit quaternion rotating unit vector {@code from} onto unit vector {@code to}. */
    private static Quaternion fromToRotation(Vec from, Vec to) {
        Vec f = normalize(from);
        Vec t = normalize(to);
        double dot = f.x() * t.x() + f.y() * t.y() + f.z() * t.z();
        if (dot > 1.0 - 1e-9) return IDENTITY;
        if (dot < -1.0 + 1e-9) {
            Vec axis = cross(new Vec(1, 0, 0), f);
            if (axis.lengthSquared() < 1e-6) axis = cross(new Vec(0, 1, 0), f);
            axis = normalize(axis);
            return new Quaternion(axis.x(), axis.y(), axis.z(), 0.0);
        }
        Vec c = cross(f, t);
        double w = 1.0 + dot;
        double len = Math.sqrt(c.x() * c.x() + c.y() * c.y() + c.z() * c.z() + w * w);
        return new Quaternion(c.x() / len, c.y() / len, c.z() / len, w / len);
    }

    private static Vec unwrapEuler(Vec cur, Vec prev) {
        return new Vec(
                unwrapAngle(cur.x(), prev.x()),
                unwrapAngle(cur.y(), prev.y()),
                unwrapAngle(cur.z(), prev.z())
        );
    }

    private static double unwrapAngle(double angle, double ref) {
        double diff = ((angle - ref) % 360.0 + 540.0) % 360.0 - 180.0;
        return ref + diff;
    }

    private static Vec cross(Vec a, Vec b) {
        return new Vec(
                a.y() * b.z() - a.z() * b.y(),
                a.z() * b.x() - a.x() * b.z(),
                a.x() * b.y() - a.y() * b.x()
        );
    }

    private static Vec normalize(Vec v) {
        double len = v.length();
        return len < EPS ? new Vec(0, 1, 0) : v.mul(1.0 / len);
    }

    private static double round4(double v) {
        double r = Math.round(v * 10000.0) / 10000.0;
        return r == 0.0 ? 0.0 : r;
    }

    private static String formatTime(double t) {
        double r = Math.round(t * 10000.0) / 10000.0;
        return Double.toString(r == 0.0 ? 0.0 : r);
    }

    private static Vec readVec(JsonObject obj, String key) {
        JsonArray arr = getArray(obj, key);
        if (arr == null || arr.size() < 3) return null;
        return new Vec(arr.get(0).getAsDouble(), arr.get(1).getAsDouble(), arr.get(2).getAsDouble());
    }

    private static String getString(JsonObject obj, String key, String defaultValue) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()
                ? el.getAsString() : defaultValue;
    }

    private static Double getDouble(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber()
                ? el.getAsDouble() : null;
    }

    private static boolean getBoolean(JsonObject obj, String key, boolean defaultValue) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isBoolean()
                ? el.getAsBoolean() : defaultValue;
    }

    private static JsonArray getArray(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonArray() ? el.getAsJsonArray() : null;
    }
}
