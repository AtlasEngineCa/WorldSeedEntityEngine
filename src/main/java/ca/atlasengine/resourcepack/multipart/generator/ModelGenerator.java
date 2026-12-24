package ca.atlasengine.resourcepack.multipart.generator;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import ca.atlasengine.resourcepack.PackBuilder;
import ca.atlasengine.resourcepack.multipart.AdditionalStates;

import java.util.HashMap;
import java.util.Map;

@org.jetbrains.annotations.ApiStatus.Internal
public class ModelGenerator {
    public static BBEntityModel generate(PackBuilder.Model modelObj) {
        JsonObject model = JsonParser.parseString(modelObj.data()).getAsJsonObject();

        JsonObject meta = getObject(model, "meta");
        String formatVersion = meta == null ? "" : getString(meta, "format_version", "");
        boolean modelBoxUv = meta != null && getBoolean(meta, "box_uv", false);
        JsonArray elements = getArray(model, "elements");
        JsonArray outliner = getArray(model, "outliner");
        JsonArray groups = getArray(model, "groups");

        IkBaker.Rig ikRig = IkBaker.parseRig(elements, outliner, groups);
        JsonObject animations = AnimationGenerator.generate(
                getArray(model, "animations"), usesLegacyAnimationCoordinates(formatVersion), ikRig);

        int width = 16;
        int height = 16;

        JsonObject resolution = getObject(model, "resolution");
        if (resolution != null) {
            JsonElement w = resolution.get("width");
            JsonElement h = resolution.get("height");
            if (w != null && w.isJsonPrimitive() && w.getAsJsonPrimitive().isNumber()) width = w.getAsInt();
            if (h != null && h.isJsonPrimitive() && h.getAsJsonPrimitive().isNumber()) height = h.getAsInt();
        }

        Map<String, JsonObject> mcmetas = new HashMap<>();
        JsonObject mcmetasObj = getObject(model, "mcmetas");
        if (mcmetasObj != null) {
            for (var mcmeta : mcmetasObj.entrySet()) {
                if (mcmeta.getValue().isJsonObject()) {
                    mcmetas.put(mcmeta.getKey(), mcmeta.getValue().getAsJsonObject());
                }
            }
        }

        Map<String, TextureGenerator.TextureData> textures = TextureGenerator.generate(
                getArray(model, "textures"), mcmetas, width, height, modelObj.sourceDirectory());
        JsonArray bones = GeoGenerator.generate(elements, outliner, groups, textures, modelBoxUv);

        JsonObject description = new JsonObject();
        description.addProperty("identifier", "geometry.unknown");
        description.addProperty("texture_width", width);
        description.addProperty("texture_height", height);

        JsonObject geoEntry = new JsonObject();
        geoEntry.add("description", description);
        geoEntry.add("bones", bones);

        JsonArray geoArray = new JsonArray();
        geoArray.add(geoEntry);

        JsonObject geometry = new JsonObject();
        geometry.addProperty("format_version", "1.12.0");
        geometry.add("minecraft:geometry", geoArray);

        JsonObject anim = new JsonObject();
        anim.addProperty("format_version", "1.8.0");
        anim.add("animations", animations);

        if (modelObj.additionalStates() != null) {
            return new BBEntityModel(geometry, anim, textures, modelObj.name(), new AdditionalStates(modelObj.additionalStates(), textures));
        }

        return new BBEntityModel(geometry, anim, textures, modelObj.name(), AdditionalStates.EMPTY());
    }

    public record BBEntityModel(JsonObject geo, JsonObject animations,
                                Map<String, TextureGenerator.TextureData> textures, String id,
                                AdditionalStates additionalStates) {
    }

    static boolean usesLegacyAnimationCoordinates(String formatVersion) {
        try {
            String major = formatVersion.split("\\.", 2)[0];
            return Integer.parseInt(major) < 5;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private static String getString(JsonObject obj, String key, String defaultValue) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()
                ? el.getAsString() : defaultValue;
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
