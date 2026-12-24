package ca.atlasengine.resourcepack.multipart.generator;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.*;

@org.jetbrains.annotations.ApiStatus.Internal
public class GeoGenerator {
    private static List<JsonObject> parseRecursive(JsonObject obj, Map<String, JsonObject> cubeMap, Map<String, JsonObject> locators,
                                                   Map<String, JsonObject> groupMap, String parent, boolean parentVisible) {
        List<JsonObject> res = new ArrayList<>();
        float scale = 0.25f;

        // bbmodel format 5.0 splits bone data (name/origin/rotation) into a top-level "groups"
        // array, leaving only {uuid, isOpen, children} stubs in the outliner. When the stub has
        // no name of its own, resolve the real bone data from the group that shares its uuid.
        JsonObject boneData = obj;
        String uuid = getString(obj, "uuid", null);
        if (uuid != null && getString(obj, "name", null) == null) {
            JsonObject group = groupMap.get(uuid);
            if (group != null) boneData = group;
        }

        // Groups marked export: false skip the entire subtree (bone + descendants).
        if (!getBoolean(obj, "export", true) || !getBoolean(boneData, "export", true)) {
            return res;
        }

        // Groups marked visibility: false skip their geometry, while preserving the bone pivot
        // for any visible descendants or animations.
        boolean thisVisible = hasBoolean(boneData, "visibility")
                ? getBoolean(boneData, "visibility", true)
                : (hasBoolean(obj, "visibility") ? getBoolean(obj, "visibility", true) : parentVisible);

        String name = getOutlinerName(boneData);
        JsonArray rawPivot = getArray(boneData, "origin");
        JsonArray pivot = new JsonArray();
        if (rawPivot == null) {
            pivot.add(0);
            pivot.add(0);
            pivot.add(0);
        } else {
            pivot.add(-rawPivot.get(0).getAsDouble() * scale);
            pivot.add(rawPivot.get(1).getAsDouble() * scale);
            pivot.add(rawPivot.get(2).getAsDouble() * scale);
        }

        JsonArray cubes = new JsonArray();

        JsonArray rawRotation = getArray(boneData, "rotation");
        JsonArray rotation = new JsonArray();
        if (rawRotation == null) {
            rotation.add(0);
            rotation.add(0);
            rotation.add(0);
        } else {
            rotation.add(-rawRotation.get(0).getAsDouble());
            rotation.add(-rawRotation.get(1).getAsDouble());
            rotation.add(rawRotation.get(2).getAsDouble());
        }

        JsonArray children = getArray(obj, "children");
        if (children != null) {
            for (JsonElement child : children) {
                if (child.isJsonObject()) {
                    res.addAll(parseRecursive(child.getAsJsonObject(), cubeMap, locators, groupMap, name, thisVisible));
                } else if (child.isJsonPrimitive() && child.getAsJsonPrimitive().isString()) {
                    String id = child.getAsString();
                    JsonObject cube = cubeMap.get(id);
                    if (cube != null) {
                        if (thisVisible) {
                            cubes.add(cube);
                        }
                        continue;
                    }
                    // a locator or camera: emit a cube-less, position-only bone so it can be queried at runtime (getLocator)
                    JsonObject locator = locators.get(id);
                    if (locator != null) res.add(buildLocator(locator, id, name, scale));
                }
            }
        }

        JsonObject thisEl = new JsonObject();
        thisEl.addProperty("name", name);
        thisEl.add("pivot", pivot);
        thisEl.add("rotation", rotation);
        thisEl.add("cubes", cubes);
        if (parent != null) {
            thisEl.addProperty("parent", parent);
        }

        res.add(thisEl);
        return res;
    }

    /** Build a cube-less, position-only geo bone for a Blockbench locator or camera so it becomes a queryable part. */
    private static JsonObject buildLocator(JsonObject locator, String id, String parent, float scale) {
        JsonArray pos = getArray(locator, "position");
        if (pos == null) pos = getArray(locator, "origin");
        JsonArray pivot = new JsonArray();
        if (pos == null) {
            pivot.add(0);
            pivot.add(0);
            pivot.add(0);
        } else {
            pivot.add(-pos.get(0).getAsDouble() * scale);
            pivot.add(pos.get(1).getAsDouble() * scale);
            pivot.add(pos.get(2).getAsDouble() * scale);
        }
        JsonArray rawRot = getArray(locator, "rotation");
        JsonArray rot = new JsonArray();
        if (rawRot == null || rawRot.size() < 3) {
            rot.add(0);
            rot.add(0);
            rot.add(0);
        } else {
            rot.add(-rawRot.get(0).getAsDouble());
            rot.add(-rawRot.get(1).getAsDouble());
            rot.add(rawRot.get(2).getAsDouble());
        }

        JsonObject builder = new JsonObject();
        builder.addProperty("name", getString(locator, "name", id));
        builder.add("pivot", pivot);
        builder.add("rotation", rot);
        builder.add("cubes", new JsonArray());
        builder.addProperty("locator", true);
        if ("camera".equals(getString(locator, "type", null))) {
            builder.addProperty("camera", true);
        }
        if (parent != null) builder.addProperty("parent", parent);
        return builder;
    }

    private static String getOutlinerName(JsonObject obj) {
        String name = getString(obj, "name", null);
        if (name != null) return name;

        String uuid = getString(obj, "uuid", null);
        if (uuid != null) return uuid;

        return "bone_" + Integer.toUnsignedString(obj.hashCode());
    }

    public static JsonArray generate(JsonArray elements, JsonArray outliner, Map<String, TextureGenerator.TextureData> textures) {
        return generate(elements, outliner, null, textures, false);
    }

    public static JsonArray generate(JsonArray elements, JsonArray outliner, JsonArray groups, Map<String, TextureGenerator.TextureData> textures) {
        return generate(elements, outliner, groups, textures, false);
    }

    public static JsonArray generate(JsonArray elements, JsonArray outliner, JsonArray groups,
                                     Map<String, TextureGenerator.TextureData> textures, boolean modelBoxUv) {
        Map<String, JsonObject> blocks = new HashMap<>();
        Map<String, JsonObject> locators = new HashMap<>();
        TextureGenerator.TextureData[] textureList = textures == null
                ? new TextureGenerator.TextureData[0]
                : textures.values().toArray(new TextureGenerator.TextureData[0]);

        Map<String, TextureGenerator.TextureData> texturesById = new HashMap<>();
        for (TextureGenerator.TextureData td : textureList) {
            texturesById.put(td.id(), td);
        }

        Map<String, JsonObject> groupMap = new HashMap<>();
        if (groups != null) {
            for (JsonElement group : groups) {
                if (!group.isJsonObject()) continue;
                JsonObject g = group.getAsJsonObject();
                String uuid = getString(g, "uuid", null);
                if (uuid != null) groupMap.put(uuid, g);
            }
        }

        float scale = 0.25f;
        if (elements != null) {
            for (JsonElement element : elements) {
                if (!element.isJsonObject()) continue;
                JsonObject el = element.getAsJsonObject();

                // Skip any element explicitly excluded from export.
                if (!getBoolean(el, "export", true)) continue;

                double inflate = 0;
                JsonElement inflateEl = el.get("inflate");
                if (inflateEl != null && inflateEl.isJsonPrimitive() && inflateEl.getAsJsonPrimitive().isNumber()) {
                    // Applied to unscaled Blockbench from/to before getJsonValues(scale, ...) scales by 0.25.
                    inflate = inflateEl.getAsDouble();
                }

                String elType = getString(el, "type", "cube");
                switch (elType) {
                    case "cube" -> {
                        if (!getBoolean(el, "visibility", true)) continue;
                        readCube(el, blocks, scale, inflate, textureList, texturesById, modelBoxUv);
                    }
                    case "locator", "camera" -> {
                        String uuid = getString(el, "uuid", null);
                        if (uuid != null) locators.put(uuid, el);
                    }
                }
            }
        }

        List<JsonObject> bonesList = new ArrayList<>();
        if (outliner != null) {
            for (JsonElement outline : outliner) {
                if (outline.isJsonObject()) {
                    bonesList.addAll(parseRecursive(outline.getAsJsonObject(), blocks, locators, groupMap, null, true));
                } else if (outline.isJsonPrimitive() && outline.getAsJsonPrimitive().isString()) {
                    String id = outline.getAsString();
                    JsonObject locator = locators.get(id);
                    if (locator != null) bonesList.add(buildLocator(locator, id, null, scale));
                }
            }
        }

        JsonArray bones = new JsonArray();
        for (JsonObject bone : bonesList) bones.add(bone);

        return bones;
    }

    private static JsonArray applyInflate(JsonArray from, double inflate) {
        JsonArray inflated = new JsonArray();
        for (int i = 0; i < from.size(); ++i) {
            inflated.add(from.get(i).getAsDouble() + inflate);
        }
        return inflated;
    }

    private static void readCube(JsonObject el, Map<String, JsonObject> blocks, float scale, double inflate,
                                 TextureGenerator.TextureData[] textureList,
                                 Map<String, TextureGenerator.TextureData> texturesById,
                                 boolean modelBoxUv) {
        JsonArray rawOrigin = getArray(el, "origin");
        JsonArray origin = new JsonArray();
        if (rawOrigin == null) {
            origin.add(0);
            origin.add(0);
            origin.add(0);
        } else {
            origin.add(-Math.round(rawOrigin.get(0).getAsDouble() * 10000 * scale) / 10000.0);
            origin.add(Math.round(rawOrigin.get(1).getAsDouble() * 10000 * scale) / 10000.0);
            origin.add(Math.round(rawOrigin.get(2).getAsDouble() * 10000 * scale) / 10000.0);
        }

        JsonArray rawFrom = getArray(el, "from");
        JsonArray rawTo = getArray(el, "to");
        if (rawFrom == null || rawTo == null || rawFrom.size() < 3 || rawTo.size() < 3) return;

        // Uninflated Blockbench dimensions are used for Box UV rectangle sizing.
        double boxSizeX = Math.abs(rawTo.get(0).getAsDouble() - rawFrom.get(0).getAsDouble());
        double boxSizeY = Math.abs(rawTo.get(1).getAsDouble() - rawFrom.get(1).getAsDouble());
        double boxSizeZ = Math.abs(rawTo.get(2).getAsDouble() - rawFrom.get(2).getAsDouble());

        JsonArray from = applyInflate(rawFrom, -inflate);
        JsonArray to = applyInflate(rawTo, inflate);

        to = getJsonValues(scale, to);
        from = getJsonValues(scale, from);

        JsonArray size = buildSize(from, to);

        JsonArray shiftedFrom = new JsonArray();
        shiftedFrom.add(-(from.get(0).getAsDouble() + size.get(0).getAsDouble()));
        shiftedFrom.add(from.get(1).getAsDouble());
        shiftedFrom.add(from.get(2).getAsDouble());
        from = shiftedFrom;

        JsonArray rawRotation = getArray(el, "rotation");
        JsonArray rotation = new JsonArray();
        if (rawRotation == null) {
            rotation.add(0);
            rotation.add(0);
            rotation.add(0);
        } else {
            rotation.add(-Math.round(rawRotation.get(0).getAsDouble() * 100) / 100.0);
            rotation.add(-Math.round(rawRotation.get(1).getAsDouble() * 100) / 100.0);
            rotation.add(Math.round(rawRotation.get(2).getAsDouble() * 100) / 100.0);
        }

        JsonObject rawFaces = getObject(el, "faces");
        boolean cubeBoxUv = hasBoolean(el, "box_uv") ? getBoolean(el, "box_uv", false) : modelBoxUv;
        JsonArray uvOffset = getArray(el, "uv_offset");
        boolean hasExplicitFaceUv = hasAnyFaceUv(rawFaces);

        JsonObject faces;
        if ((cubeBoxUv || uvOffset != null) && !hasExplicitFaceUv) {
            boolean mirrorUv = getBoolean(el, "mirror_uv", false);
            double u = (uvOffset != null && uvOffset.size() >= 1) ? uvOffset.get(0).getAsDouble() : 0.0;
            double v = (uvOffset != null && uvOffset.size() >= 2) ? uvOffset.get(1).getAsDouble() : 0.0;
            JsonObject boxFaces = buildBoxUvFaces(el, rawFaces, u, v, boxSizeX, boxSizeY, boxSizeZ, mirrorUv);
            faces = parseFaces(boxFaces, textureList);
        } else {
            faces = rawFaces == null ? new JsonObject() : parseFaces(rawFaces, textureList);
        }

        JsonObject built = new JsonObject();
        built.add("origin", from);
        built.add("size", size);
        built.add("pivot", origin);
        built.add("rotation", rotation);
        built.add("uv", faces);

        // Preserve cube shading flag when explicitly disabled.
        if (hasBoolean(el, "shade") && !getBoolean(el, "shade", true)) {
            built.addProperty("shade", false);
        }

        // Preserve emissive / light_emission metadata from cube or referenced textures.
        int lightEmission = detectCubeLightEmission(el, faces, texturesById);
        if (lightEmission > 0) {
            built.addProperty("light_emission", lightEmission);
        }

        String uuid = getString(el, "uuid", null);
        if (uuid != null) blocks.put(uuid, built);
    }

    private static boolean hasAnyFaceUv(JsonObject rawFaces) {
        if (rawFaces == null || rawFaces.isEmpty()) return false;
        for (var entry : rawFaces.entrySet()) {
            if (!entry.getValue().isJsonObject()) continue;
            JsonArray uv = getArray(entry.getValue().getAsJsonObject(), "uv");
            if (uv != null && uv.size() >= 4) return true;
        }
        return false;
    }

    /**
     * Generates exact Bedrock / Blockbench Box-UV 6-face rectangles from cube dimensions and {@code uv_offset},
     * honoring {@code mirror_uv} (mirroring U coordinates on all faces and swapping east/west rectangles).
     */
    private static JsonObject buildBoxUvFaces(JsonObject cubeEl, JsonObject rawFaces,
                                              double u, double v, double w, double h, double d,
                                              boolean mirrorUv) {
        JsonObject res = new JsonObject();
        JsonElement cubeTexture = cubeEl.get("texture");

        // Standard Bedrock Box UV layout:
        //          [  up  ] [ down ]
        // [ east ] [north ] [ west ] [south ]
        double[] northUv = mirrorUv
                ? new double[]{u + d + w, v + d, u + d, v + d + h}
                : new double[]{u + d, v + d, u + d + w, v + d + h};
        double[] southUv = mirrorUv
                ? new double[]{u + d + w + d + w, v + d, u + d + w + d, v + d + h}
                : new double[]{u + d + w + d, v + d, u + d + w + d + w, v + d + h};
        double[] eastUv = mirrorUv
                ? new double[]{u + d + w + d, v + d, u + d + w, v + d + h}
                : new double[]{u, v + d, u + d, v + d + h};
        double[] westUv = mirrorUv
                ? new double[]{u + d, v + d, u, v + d + h}
                : new double[]{u + d + w, v + d, u + d + w + d, v + d + h};
        double[] upUv = mirrorUv
                ? new double[]{u + d, v + d, u + d + w, v}
                : new double[]{u + d + w, v + d, u + d, v};
        double[] downUv = mirrorUv
                ? new double[]{u + d + w, v, u + d + w + w, v + d}
                : new double[]{u + d + w + w, v, u + d + w, v + d};

        addBoxFace(res, rawFaces, cubeTexture, "north", northUv);
        addBoxFace(res, rawFaces, cubeTexture, "east", eastUv);
        addBoxFace(res, rawFaces, cubeTexture, "south", southUv);
        addBoxFace(res, rawFaces, cubeTexture, "west", westUv);
        addBoxFace(res, rawFaces, cubeTexture, "up", upUv);
        addBoxFace(res, rawFaces, cubeTexture, "down", downUv);
        return res;
    }

    private static void addBoxFace(JsonObject target, JsonObject rawFaces, JsonElement cubeTexture,
                                   String faceName, double[] uvCoords) {
        JsonObject rawFace = rawFaces != null ? getObject(rawFaces, faceName) : null;
        JsonElement texEl;
        if (rawFace != null && rawFace.has("texture")) {
            texEl = rawFace.get("texture");
        } else if (cubeTexture != null) {
            texEl = cubeTexture;
        } else {
            texEl = new JsonPrimitive(0);
        }

        JsonArray uv = new JsonArray();
        for (double c : uvCoords) uv.add(c);

        JsonObject faceObj = new JsonObject();
        faceObj.add("uv", uv);
        faceObj.add("texture", texEl == null ? com.google.gson.JsonNull.INSTANCE : texEl.deepCopy());
        if (rawFace != null && rawFace.has("rotation")) {
            faceObj.add("rotation", rawFace.get("rotation").deepCopy());
        }
        target.add(faceName, faceObj);
    }

    private static int detectCubeLightEmission(JsonObject cubeEl, JsonObject faces,
                                               Map<String, TextureGenerator.TextureData> texturesById) {
        JsonElement explicit = cubeEl.get("light_emission");
        if (explicit != null && explicit.isJsonPrimitive() && explicit.getAsJsonPrimitive().isNumber()) {
            return Math.clamp(explicit.getAsInt(), 0, 15);
        }
        String renderMode = getString(cubeEl, "render_mode", "").trim().toLowerCase(Locale.ROOT);
        if (renderMode.equals("emissive")) return 15;

        int maxEmission = 0;
        if (faces != null) {
            for (var entry : faces.entrySet()) {
                if (!entry.getValue().isJsonObject()) continue;
                String texId = getString(entry.getValue().getAsJsonObject(), "texture", null);
                if (texId == null) continue;
                TextureGenerator.TextureData td = texturesById.get(texId);
                if (td != null && td.lightEmission() > maxEmission) {
                    maxEmission = td.lightEmission();
                }
            }
        }
        return maxEmission;
    }

    private static JsonArray getJsonValues(float scale, JsonArray from) {
        JsonArray res = new JsonArray();
        res.add(Math.round(from.get(0).getAsDouble() * 10000 * scale) / 10000.0);
        res.add(Math.round(from.get(1).getAsDouble() * 10000 * scale) / 10000.0);
        res.add(Math.round(from.get(2).getAsDouble() * 10000 * scale) / 10000.0);
        return res;
    }

    private static JsonObject parseFaces(JsonObject obj, TextureGenerator.TextureData[] textureList) {
        JsonObject res = new JsonObject();

        for (var entry : obj.entrySet()) {
            boolean invert = (entry.getKey().equals("up") || entry.getKey().equals("down"));

            String face = entry.getKey();
            if (!entry.getValue().isJsonObject()) continue;
            JsonObject faceObj = entry.getValue().getAsJsonObject();

            // Skip untextured faces (missing, null, false, or negative texture index).
            String texture = resolveFaceTexture(faceObj.get("texture"), textureList);
            if (texture == null) continue;

            JsonArray shape = getArray(faceObj, "uv");
            if (shape == null || shape.size() < 4) continue;
            JsonElement rotation = faceObj.get("rotation");

            double u0 = shape.get(0).getAsDouble();
            double v0 = shape.get(1).getAsDouble();
            double su = shape.get(2).getAsDouble() - u0;
            double sv = shape.get(3).getAsDouble() - v0;

            JsonArray from = new JsonArray();
            JsonArray size = new JsonArray();
            if (invert) {
                from.add(u0 + su);
                from.add(v0 + sv);
                size.add(-su);
                size.add(-sv);
            } else {
                from.add(u0);
                from.add(v0);
                size.add(su);
                size.add(sv);
            }

            JsonObject faceParsed = new JsonObject();
            faceParsed.add("uv", from);
            faceParsed.add("uv_size", size);
            faceParsed.addProperty("texture", texture);

            if (rotation != null && rotation.isJsonPrimitive() && rotation.getAsJsonPrimitive().isNumber()) {
                faceParsed.add("rotation", rotation.deepCopy());
            }

            res.add(face, faceParsed);
        }

        return res;
    }

    private static String resolveFaceTexture(JsonElement n, TextureGenerator.TextureData[] textureList) {
        if (n == null || n.isJsonNull() || !n.isJsonPrimitive()) return null;
        JsonPrimitive prim = n.getAsJsonPrimitive();
        if (prim.isBoolean()) {
            return null;
        }
        if (prim.isNumber()) {
            int nInt = prim.getAsInt();
            if (nInt < 0) return null;
            if (nInt < textureList.length) return textureList[nInt].id();
            return "#" + nInt;
        }
        if (prim.isString()) {
            String s = prim.getAsString().trim();
            if (s.isEmpty()) return null;
            try {
                int nInt = Integer.parseInt(s);
                if (nInt < 0) return null;
                if (nInt < textureList.length) return textureList[nInt].id();
                return "#" + nInt;
            } catch (NumberFormatException ignored) {
                return s;
            }
        }
        return null;
    }

    private static JsonArray buildSize(JsonArray from, JsonArray to) {
        JsonArray res = new JsonArray();

        for (int i = 0; i < from.size(); i++) {
            double start = from.get(i).getAsDouble();
            double end = to.get(i).getAsDouble();

            res.add(Math.round((end - start) * 100000) / 100000.0);
        }

        return res;
    }

    private static String getString(JsonObject obj, String key, String defaultValue) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()
                ? el.getAsString() : defaultValue;
    }

    private static boolean hasBoolean(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isBoolean();
    }

    private static boolean getBoolean(JsonObject obj, String key, boolean defaultValue) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isBoolean()
                ? el.getAsBoolean() : defaultValue;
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
