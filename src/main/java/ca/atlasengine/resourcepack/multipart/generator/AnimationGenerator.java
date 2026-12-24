package ca.atlasengine.resourcepack.multipart.generator;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@org.jetbrains.annotations.ApiStatus.Internal
public class AnimationGenerator {
    public static JsonObject generate(JsonArray animationRaw) {
        return generate(animationRaw, true, null);
    }

    /**
     * Convert Blockbench animations to the runtime animation format.
     *
     * @param legacyCoordinates {@code true} for pre-5.0 bbmodels, whose animation values use the
     *                          legacy Bedrock coordinate convention
     */
    public static JsonObject generate(JsonArray animationRaw, boolean legacyCoordinates) {
        return generate(animationRaw, legacyCoordinates, null);
    }

    /**
     * Convert Blockbench animations to the runtime animation format, optionally baking IK null-object
     * chains into standard bone rotation keyframes.
     */
    static JsonObject generate(JsonArray animationRaw, boolean legacyCoordinates, IkBaker.Rig ikRig) {
        JsonObject animations = new JsonObject();
        if (animationRaw == null) return animations;

        for (int i = 0; i < animationRaw.size(); i++) {
            JsonElement animEl = animationRaw.get(i);
            if (!animEl.isJsonObject()) continue;
            JsonObject animation = animEl.getAsJsonObject();

            String name = getString(animation, "name", null);
            if (name == null) continue;
            Double lengthNumber = getDouble(animation, "length");
            double length = lengthNumber == null ? 0 : lengthNumber;

            JsonObject bones = new JsonObject();
            JsonArray effects = new JsonArray();

            JsonObject foundAnimations = getObject(animation, "animators");
            if (foundAnimations != null) {
                for (var animatorEntry : foundAnimations.entrySet()) {
                    JsonElement animatorValue = animatorEntry.getValue();
                    if (!animatorValue.isJsonObject()) continue;
                    JsonObject animator = animatorValue.getAsJsonObject();

                    String type = getString(animator, "type", "bone");

                    if (type.equals("effect")) {
                        JsonArray effectKeyframes = getArray(animator, "keyframes");
                        if (effectKeyframes != null) {
                            for (int k = 0; k < effectKeyframes.size(); k++) {
                                JsonElement kfEl = effectKeyframes.get(k);
                                if (!kfEl.isJsonObject()) continue;
                                JsonObject keyframe = kfEl.getAsJsonObject();
                                String channel = getString(keyframe, "channel", "");
                                if (!channel.equals("sound") && !channel.equals("particle") && !channel.equals("timeline")) continue;
                                Double effectTime = getDouble(keyframe, "time");
                                if (effectTime == null) continue;
                                JsonArray dataPoints = getArray(keyframe, "data_points");
                                int count = (dataPoints == null || dataPoints.isEmpty()) ? 1 : dataPoints.size();
                                for (int dp = 0; dp < count; dp++) {
                                    JsonObject data = (dataPoints != null && dp < dataPoints.size() && dataPoints.get(dp).isJsonObject())
                                            ? dataPoints.get(dp).getAsJsonObject() : new JsonObject();
                                    JsonObject effect = new JsonObject();
                                    effect.addProperty("time", effectTime);
                                    effect.addProperty("channel", channel);
                                    addOptionalString(effect, data, "effect");
                                    addOptionalString(effect, data, "locator");
                                    addOptionalString(effect, data, "script");
                                    addOptionalString(effect, data, "file");
                                    addOptionalString(effect, data, "source");
                                    addOptionalNumber(effect, data, "volume");
                                    addOptionalNumber(effect, data, "pitch");
                                    effects.add(effect);
                                }
                            }
                        }
                        continue;
                    }

                    if (!type.equals("bone") && !type.equals("camera") && !type.equals("locator")) continue;
                    String boneName = getString(animator, "name", null);
                    if (boneName == null) continue; // malformed animator without a bone name

                    List<Map.Entry<Double, JsonObject>> rotation = new ArrayList<>();
                    List<Map.Entry<Double, JsonObject>> position = new ArrayList<>();
                    List<Map.Entry<Double, JsonObject>> scale = new ArrayList<>();
                    List<Map.Entry<Double, JsonElement>> visibility = new ArrayList<>();

                    JsonArray keyframes = getArray(animator, "keyframes");
                    if (keyframes == null) continue;

                    for (int k = 0; k < keyframes.size(); k++) {
                        JsonElement kfEl = keyframes.get(k);
                        if (!kfEl.isJsonObject()) continue;
                        JsonObject keyframe = kfEl.getAsJsonObject();
                        String channel = getString(keyframe, "channel", null);
                        Double timeNumber = getDouble(keyframe, "time");
                        if (channel == null || timeNumber == null) continue;

                        double time = timeNumber;
                        if (channel.equals("visibility")) {
                            JsonElement visVal = extractVisibilityValue(keyframe);
                            if (visVal != null) {
                                visibility.add(Map.entry(time, visVal));
                            }
                            continue;
                        }

                        JsonArray dataPoints = getArray(keyframe, "data_points");
                        if (dataPoints == null) continue; // skip malformed keyframe

                        String interpolation = getString(keyframe, "interpolation", "linear");

                        JsonObject built = new JsonObject();
                        built.add("post", legacyCoordinates ? dataPoints.deepCopy() : mirrorForRuntime(dataPoints, channel));
                        built.addProperty("lerp_mode", interpolation);

                        boolean mirrorX = !legacyCoordinates && (channel.equals("rotation") || channel.equals("position"));
                        boolean mirrorY = !legacyCoordinates && channel.equals("rotation");
                        copyBezierHandles(keyframe, built, mirrorX, mirrorY);

                        switch (channel) {
                            case "rotation" -> rotation.add(Map.entry(time, built));
                            case "position" -> position.add(Map.entry(time, built));
                            case "scale" -> scale.add(Map.entry(time, built));
                        }
                    }

                    JsonObject built = new JsonObject();
                    built.add("rotation", sortedKeyframes(rotation));
                    built.add("position", sortedKeyframes(position));
                    built.add("scale", sortedKeyframes(scale));
                    if (!visibility.isEmpty()) {
                        built.add("visibility", sortedElements(visibility));
                    }

                    bones.add(boneName, built);
                }

                // Bake any IK null-object chains at 20 Hz into standard bone rotation keyframes.
                if (ikRig != null && ikRig.hasIk()) {
                    IkBaker.bakeAnimation(ikRig, foundAnimations, length, legacyCoordinates, bones);
                }
            }

            JsonObject built = new JsonObject();
            String loopMode = getString(animation, "loop", "once").trim().toLowerCase(Locale.ROOT);
            switch (loopMode) {
                case "loop" -> built.addProperty("loop", true);
                case "hold", "hold_on_last_frame" -> built.addProperty("loop", "hold_on_last_frame");
                default -> built.addProperty("loop", false);
            }
            built.addProperty("animation_length", length);

            copyTimingOrWeight(built, animation, "start_delay");
            copyTimingOrWeight(built, animation, "loop_delay");
            copyTimingOrWeight(built, animation, "blend_weight");
            addOptionalNonBlankString(built, animation, "anim_time_update");
            JsonElement overrideEl = animation.get("override");
            if (overrideEl != null && overrideEl.isJsonPrimitive() && overrideEl.getAsJsonPrimitive().isBoolean()
                    && overrideEl.getAsBoolean()) {
                built.addProperty("override", true);
            }

            JsonArray markers = parseMarkers(getArray(animation, "markers"));
            if (markers != null && !markers.isEmpty()) {
                built.add("markers", markers);
            }

            built.add("bones", bones);
            built.add("effects", effects);

            animations.add(name, built);
        }

        return animations;
    }

    static void copyBezierHandles(JsonObject keyframe, JsonObject built, boolean mirrorX, boolean mirrorY) {
        copyBezierVec(keyframe, built, "bezier_left_time", false, false);
        copyBezierVec(keyframe, built, "bezier_left_value", mirrorX, mirrorY);
        copyBezierVec(keyframe, built, "bezier_right_time", false, false);
        copyBezierVec(keyframe, built, "bezier_right_value", mirrorX, mirrorY);
    }

    private static void copyBezierVec(JsonObject keyframe, JsonObject built, String key, boolean mirrorX, boolean mirrorY) {
        JsonArray arr = getArray(keyframe, key);
        if (arr == null || arr.size() < 3) return;
        JsonArray copy = new JsonArray();
        for (int axis = 0; axis < 3; axis++) {
            JsonElement el = arr.get(axis);
            boolean negate = (axis == 0 && mirrorX) || (axis == 1 && mirrorY);
            copy.add(negate ? negate(el) : el.deepCopy());
        }
        built.add(key, copy);
    }

    private static JsonElement extractVisibilityValue(JsonObject keyframe) {
        JsonArray dataPoints = getArray(keyframe, "data_points");
        if (dataPoints != null && !dataPoints.isEmpty()) {
            JsonElement first = dataPoints.get(0);
            if (first.isJsonPrimitive()) {
                return normalizeVisibilityPrimitive(first.getAsJsonPrimitive());
            }
            if (first.isJsonObject()) {
                JsonObject dp = first.getAsJsonObject();
                for (String key : new String[]{"visibility", "visible", "value", "x"}) {
                    JsonElement v = dp.get(key);
                    if (v != null && v.isJsonPrimitive()) {
                        return normalizeVisibilityPrimitive(v.getAsJsonPrimitive());
                    }
                }
            }
        }
        JsonElement direct = keyframe.get("visibility");
        if (direct == null) direct = keyframe.get("value");
        if (direct != null && direct.isJsonPrimitive()) {
            return normalizeVisibilityPrimitive(direct.getAsJsonPrimitive());
        }
        return null;
    }

    private static JsonElement normalizeVisibilityPrimitive(JsonPrimitive prim) {
        if (prim.isBoolean()) return prim.deepCopy();
        if (prim.isNumber()) return new JsonPrimitive(prim.getAsDouble() != 0.0);
        if (prim.isString()) {
            String raw = prim.getAsString().trim();
            if (raw.equalsIgnoreCase("true")) return new JsonPrimitive(true);
            if (raw.equalsIgnoreCase("false")) return new JsonPrimitive(false);
            try {
                return new JsonPrimitive(Double.parseDouble(raw) != 0.0);
            } catch (NumberFormatException ignored) {
                return raw.isEmpty() ? null : new JsonPrimitive(raw);
            }
        }
        return null;
    }

    private static JsonArray parseMarkers(JsonArray rawMarkers) {
        if (rawMarkers == null || rawMarkers.isEmpty()) return null;
        List<JsonObject> parsed = new ArrayList<>();
        for (JsonElement el : rawMarkers) {
            if (!el.isJsonObject()) continue;
            JsonObject m = el.getAsJsonObject();
            Double time = getDouble(m, "time");
            if (time == null || !Double.isFinite(time) || time < 0) continue;
            String name = getString(m, "name", getString(m, "text", ""));
            JsonObject out = new JsonObject();
            out.addProperty("time", time);
            out.addProperty("name", name);
            JsonElement color = m.get("color");
            if (color != null && color.isJsonPrimitive()) {
                out.add("color", color.deepCopy());
            }
            parsed.add(out);
        }
        parsed.sort(Comparator.comparingDouble(o -> o.get("time").getAsDouble()));
        JsonArray res = new JsonArray();
        for (JsonObject o : parsed) res.add(o);
        return res;
    }

    private static void copyTimingOrWeight(JsonObject target, JsonObject source, String key) {
        JsonElement el = source.get(key);
        if (el == null || !el.isJsonPrimitive()) return;
        JsonPrimitive prim = el.getAsJsonPrimitive();
        if (prim.isNumber()) {
            double v = prim.getAsDouble();
            if (Double.isFinite(v)) target.addProperty(key, v);
        } else if (prim.isString()) {
            String s = prim.getAsString().trim();
            if (!s.isEmpty()) target.addProperty(key, s);
        }
    }

    private static void addOptionalNonBlankString(JsonObject target, JsonObject source, String key) {
        JsonElement el = source.get(key);
        if (el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()) {
            String s = el.getAsString().trim();
            if (!s.isEmpty()) target.addProperty(key, s);
        }
    }

    /** Keyframes keyed by their time, in ascending (stable) time order. */
    private static JsonObject sortedKeyframes(List<Map.Entry<Double, JsonObject>> keyframes) {
        keyframes.sort(Map.Entry.comparingByKey());
        JsonObject json = new JsonObject();
        for (var keyframe : keyframes) {
            json.add(keyframe.getKey().toString(), keyframe.getValue());
        }
        return json;
    }

    private static JsonObject sortedElements(List<Map.Entry<Double, JsonElement>> keyframes) {
        keyframes.sort(Map.Entry.comparingByKey());
        JsonObject json = new JsonObject();
        for (var keyframe : keyframes) {
            json.add(keyframe.getKey().toString(), keyframe.getValue());
        }
        return json;
    }

    private static JsonArray mirrorForRuntime(JsonArray points, String channel) {
        boolean mirrorX = channel.equals("rotation") || channel.equals("position");
        boolean mirrorY = channel.equals("rotation");
        if (!mirrorX && !mirrorY) return points.deepCopy();

        JsonArray result = new JsonArray();
        for (JsonElement value : points) {
            if (!value.isJsonObject()) {
                result.add(value.deepCopy());
                continue;
            }
            JsonObject point = value.getAsJsonObject();
            JsonObject mirrored = point.deepCopy();
            if (mirrorX && point.has("x")) mirrored.add("x", negate(point.get("x")));
            if (mirrorY && point.has("y")) mirrored.add("y", negate(point.get("y")));
            result.add(mirrored);
        }
        return result;
    }

    private static void addOptionalString(JsonObject target, JsonObject source, String key) {
        JsonElement el = source.get(key);
        if (el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()) {
            target.addProperty(key, el.getAsString());
        }
    }

    private static void addOptionalNumber(JsonObject target, JsonObject source, String key) {
        JsonElement el = source.get(key);
        if (el != null && el.isJsonPrimitive()) {
            JsonPrimitive prim = el.getAsJsonPrimitive();
            if (prim.isNumber()) {
                target.addProperty(key, prim.getAsDouble());
            } else if (prim.isString()) {
                try {
                    target.addProperty(key, Double.parseDouble(prim.getAsString().trim()));
                } catch (NumberFormatException ignored) {
                }
            }
        }
    }

    private static JsonElement negate(JsonElement value) {
        if (value != null && value.isJsonPrimitive()) {
            JsonPrimitive prim = value.getAsJsonPrimitive();
            if (prim.isNumber()) {
                return new JsonPrimitive(-prim.getAsDouble());
            }
            if (prim.isString()) {
                String raw = prim.getAsString().trim();
                if (raw.isEmpty()) return new JsonPrimitive(0);
                try {
                    return new JsonPrimitive(-Double.parseDouble(raw));
                } catch (NumberFormatException ignored) {
                    return new JsonPrimitive("-(" + raw + ")");
                }
            }
        }
        return value;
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

    private static JsonObject getObject(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonObject() ? el.getAsJsonObject() : null;
    }

    private static JsonArray getArray(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonArray() ? el.getAsJsonArray() : null;
    }
}
