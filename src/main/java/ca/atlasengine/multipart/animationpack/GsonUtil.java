package ca.atlasengine.multipart.animationpack;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Small Gson access helpers for reading animation-pack JSON manifests. */
final class GsonUtil {
    private GsonUtil() {}

    static JsonObject readObject(Path file) throws IOException {
        try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            JsonElement element = JsonParser.parseReader(reader);
            if (element == null || !element.isJsonObject()) {
                throw new IllegalArgumentException("Expected JSON object in " + file);
            }
            return element.getAsJsonObject();
        }
    }

    static boolean isNull(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return el == null || el.isJsonNull();
    }

    static JsonObject getObject(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonObject() ? el.getAsJsonObject() : null;
    }

    static JsonArray getArray(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonArray() ? el.getAsJsonArray() : null;
    }

    static int getInt(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Missing integer field: " + key);
        }
        return el.getAsInt();
    }

    static int getInt(JsonObject obj, String key, int defaultValue) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber()
                ? el.getAsInt() : defaultValue;
    }

    static double getDouble(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Missing numeric field: " + key);
        }
        return el.getAsDouble();
    }

    static boolean getBoolean(JsonObject obj, String key, boolean defaultValue) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isBoolean()
                ? el.getAsBoolean() : defaultValue;
    }

    static String getString(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("Missing string field: " + key);
        }
        return el.getAsString();
    }

    static String getString(JsonObject obj, String key, String defaultValue) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()
                ? el.getAsString() : defaultValue;
    }
}
