package ca.atlasengine.multipart;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import ca.atlasengine.multipart.animations.FrameProvider;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

public class ModelLoader {
    protected static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final Map<String, JsonObject> loadedAnimations = new ConcurrentHashMap<>();
    private static final Map<String, JsonObject> loadedModels = new ConcurrentHashMap<>();

    // Names identify playback instances, not curve content. Bound retained providers by both
    // channel count and precomputed frame count; live animations keep their own references.
    private record FrameKey(AnimationType type, int ticks, boolean computed, String source) {}
    private static final LinkedHashMap<FrameKey, FrameProvider> frameCache = new LinkedHashMap<>(16, .75f, true);
    // One detailed model can have thousands of distinct curves and hundreds of thousands of
    // frames (a 34-animation, 158-bone rig: 1,800 curves, 320,000 frames). A curve that does not
    // fit here is compiled again and held privately by every model instance, which costs each
    // spawn tens of milliseconds and megabytes. The defaults hold roughly 300 MB at most.
    private static final int MAX_FRAME_PROVIDERS = ConfigProblem.whole("wsee.frameCache.curves", 131_072, 0);
    private static final long MAX_CACHED_FRAMES = ConfigProblem.whole("wsee.frameCache.frames", 6_000_000L, 0, Long.MAX_VALUE);
    /** Limits of the shared frame cache: distinct curves, and precomputed frames in total. */
    public static int frameCacheCurveLimit() { return MAX_FRAME_PROVIDERS; }
    public static long frameCacheFrameLimit() { return MAX_CACHED_FRAMES; }
    private static long cachedFrames;
    private static long cacheGeneration;

    private record OwnedCurve(AnimationType type, int ticks, boolean computed, FrameProvider provider) {}
    /** Curves of the loader's own animation files, by the identity of their JSON element. */
    private static final Map<JsonElement, OwnedCurve> ownedCurves = new IdentityHashMap<>();

    /**
     * {@link #cachedFrames} for a channel of an animation file this loader read and keeps
     * ({@link #loadAnimations}). That JSON is never changed, so the element itself identifies
     * the curve: every model instance after the first skips copying and serialising it, which
     * is most of what spawning a detailed model costs.
     */
    @org.jetbrains.annotations.ApiStatus.Internal
    public static FrameProvider cachedOwnFrames(AnimationType type, int ticks, boolean computed,
                                                JsonElement source, Function<JsonElement, FrameProvider> compile) {
        synchronized (frameCache) {
            OwnedCurve owned = ownedCurves.get(source);
            if (owned != null && owned.type == type && owned.ticks == ticks && owned.computed == computed) return owned.provider;
        }
        FrameProvider provider = cachedFrames(type, ticks, computed, source, compile);
        synchronized (frameCache) { ownedCurves.put(source, new OwnedCurve(type, ticks, computed, provider)); }
        return provider;
    }

    public static FrameProvider cachedFrames(AnimationType type, int ticks, boolean computed,
                                             JsonElement source, Function<JsonElement, FrameProvider> compile) {
        JsonElement snapshot = source.deepCopy();
        // Preserve authored key ordering: interpolation can depend on it.
        FrameKey key = new FrameKey(type, ticks, computed, snapshot.toString());
        long generation;
        synchronized (frameCache) {
            FrameProvider existing = frameCache.get(key);
            if (existing != null) return existing;
            generation = cacheGeneration;
        }
        FrameProvider provider = Objects.requireNonNull(compile.apply(snapshot));
        contents.put(provider, contentOf(key));
        synchronized (frameCache) {
            // A cache clear during compilation must not repopulate the cleared generation.
            if (generation != cacheGeneration) return provider;
            FrameProvider existing = frameCache.get(key);
            if (existing != null) return existing;
            long cost = frameCost(key);
            if (cost > MAX_CACHED_FRAMES) return provider;
            frameCache.put(key, provider);
            cachedFrames += cost;
            while (frameCache.size() > MAX_FRAME_PROVIDERS || cachedFrames > MAX_CACHED_FRAMES) {
                var eldest = frameCache.pollFirstEntry();
                cachedFrames -= frameCost(eldest.getKey());
            }
        }
        return provider;
    }

    /** What each provider was compiled from, as a hash that is the same in every run. */
    private static final Map<FrameProvider, byte[]> contents = Collections.synchronizedMap(new WeakHashMap<>());

    /** A hash of the keyframes behind a provider, or null for one that was not compiled here. */
    @org.jetbrains.annotations.ApiStatus.Internal
    public static byte[] contentOf(FrameProvider provider) { return contents.get(provider); }

    private static byte[] contentOf(FrameKey key) {
        try {
            return java.security.MessageDigest.getInstance("SHA-256").digest((key.type + " " + key.ticks + " " + key.computed + " " + key.source)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static long frameCost(FrameKey key) {
        return key.computed ? 1 : Math.max(1L, (long) key.ticks + 1);
    }

    public static void clearCache() {
        synchronized (frameCache) {
            frameCache.clear();
            ownedCurves.clear();
            cachedFrames = 0;
            cacheGeneration++;
        }
        loadedAnimations.clear();
        loadedModels.clear();
        ca.atlasengine.multipart.mql.MQLPoint.clearCache();
        ca.atlasengine.multipart.mql.ShaderExpression.clearCache();
    }

    public static JsonObject loadAnimations(String toLoad) {
        JsonObject cached = loadedAnimations.get(toLoad);
        if (cached != null) return cached;

        JsonObject animations = readJson(ModelEngine.getAnimationPath(toLoad));
        if (animations != null) loadedAnimations.put(toLoad, animations);
        return animations;
    }

    public static JsonObject loadModel(String id) {
        JsonObject cached = loadedModels.get(id);
        if (cached != null) return cached;

        JsonObject model = readJson(ModelEngine.getGeoPath(id));
        if (model != null) loadedModels.put(id, model);
        return model;
    }

    /** Parses a JSON object file, or returns null (after logging) when it cannot be read. */
    private static JsonObject readJson(Path path) {
        try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            return GSON.fromJson(reader, JsonObject.class);
        } catch (IOException e) {
            ConfigProblem.report("Cannot read the model file " + path.toAbsolutePath() + ": " + e + ". Build the pack again and load the whole folder.");
            return null;
        } catch (JsonParseException e) {
            ConfigProblem.report("The model file " + path.toAbsolutePath() + " is damaged: " + e.getMessage() + ". Build the pack again.");
            throw e;
        }
    }

    public static Map<String, JsonObject> parseAnimations(String animationString) {
        Map<String, JsonObject> res = new LinkedHashMap<>();

        JsonObject animations = GSON.fromJson(new StringReader(animationString), JsonObject.class);
        for (Map.Entry<String, JsonElement> animation : animations.get("animations").getAsJsonObject().entrySet()) {
            res.put(animation.getKey(), animation.getValue().getAsJsonObject());
        }

        return res;
    }

    public enum AnimationType {
        ROTATION, SCALE, TRANSLATION
    }
}
