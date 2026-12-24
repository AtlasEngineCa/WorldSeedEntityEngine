package ca.atlasengine.resourcepack.multipart.generator;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import javax.imageio.ImageIO;
import java.awt.AlphaComposite;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@org.jetbrains.annotations.ApiStatus.Internal
public class TextureGenerator {
    private static final Logger LOGGER = System.getLogger(TextureGenerator.class.getName());
    private static final byte[] BLANK_PNG = createBlankPng();

    private static byte[] createBlankPng() {
        try {
            BufferedImage blank = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(blank, "png", out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    public record TextureData(byte[] value, int width, int height, String name, String id, JsonObject mcmeta, int lightEmission) {
        public TextureData(byte[] value, int width, int height, String name, String id, JsonObject mcmeta) {
            this(value, width, height, name, id, mcmeta, 0);
        }
    }

    public static Map<String, TextureData> generate(JsonArray textures, Map<String, JsonObject> mcmetas, int width, int height) {
        return generate(textures, mcmetas, width, height, null);
    }

    public static Map<String, TextureData> generate(JsonArray textures, Map<String, JsonObject> mcmetas, int width, int height, Path sourceDir) {
        Map<String, TextureData> textureMap = new LinkedHashMap<>();
        if (textures == null) return textureMap;

        int index = 0;
        for (JsonElement texture : textures) {
            if (!texture.isJsonObject()) continue;
            JsonObject textureObj = texture.getAsJsonObject();
            // Blockbench cube face.texture references textures by 0-based array index, not texture.id
            // (many .bbmodel files contain duplicate or non-sequential texture.id values).
            String id = String.valueOf(index++);

            Map.Entry<String, TextureData> entry = parseTexture(id, textureObj, mcmetas, height, width, sourceDir);
            textureMap.put(entry.getKey(), entry.getValue());
        }

        return textureMap;
    }

    private static Map.Entry<String, TextureData> parseTexture(String id, JsonObject textureObj, Map<String, JsonObject> mcmetas,
                                                               int height, int width, Path sourceDir) {
        String name = getString(textureObj, "name", id);
        byte[] data = resolveTextureBytes(id, name, textureObj, width, height, sourceDir);

        int imgWidth = 0;
        int imgHeight = 0;
        try {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(data));
            if (img != null) {
                imgWidth = img.getWidth();
                imgHeight = img.getHeight();
            }
        } catch (IOException ignored) {
        }

        JsonObject mcmeta = buildMcmeta(textureObj, mcmetas, imgWidth, imgHeight);
        int lightEmission = detectTextureLightEmission(textureObj, name);

        return Map.entry(id, new TextureData(data, width, height, name, id, mcmeta, lightEmission));
    }

    private static byte[] resolveTextureBytes(String id, String name, JsonObject textureObj,
                                              int fallbackWidth, int fallbackHeight, Path sourceDir) {
        String parentSource = getString(textureObj, "source", getString(textureObj, "data_url", ""));
        JsonElement layersEl = textureObj.get("layers");
        boolean hasLayers = layersEl != null && layersEl.isJsonArray() && !layersEl.getAsJsonArray().isEmpty();
        boolean layersEnabled = getBoolean(textureObj, "layers_enabled", true);

        if (hasLayers && layersEnabled) {
            JsonArray layers = layersEl.getAsJsonArray();
            boolean shouldComposite = layers.size() > 1
                    || !parentSource.startsWith("data:")
                    || hasBoolean(textureObj, "layers_enabled");
            if (shouldComposite) {
                byte[] composited = compositeLayers(layers, textureObj, fallbackWidth, fallbackHeight, sourceDir);
                if (composited != null) return composited;
            }
        }

        byte[] embedded = decodeDataUrl(parentSource, name);
        if (embedded != null) return embedded;

        byte[] external = resolveExternalTexture(textureObj, sourceDir);
        if (external != null) return external;

        if (hasLayers) {
            byte[] composited = compositeLayers(layersEl.getAsJsonArray(), textureObj, fallbackWidth, fallbackHeight, sourceDir);
            if (composited != null) return composited;
        }

        LOGGER.log(Level.WARNING, ca.atlasengine.multipart.ConfigProblem.red("Texture '" + name + "' (id=" + id + ") has no embedded or resolvable image data; using a blank placeholder."));
        return BLANK_PNG;
    }

    private record LoadedLayer(BufferedImage image, float opacity, int offsetX, int offsetY) {}

    private static byte[] compositeLayers(JsonArray layers, JsonObject parentObj,
                                          int fallbackWidth, int fallbackHeight, Path sourceDir) {
        List<LoadedLayer> loaded = new ArrayList<>();
        boolean sawAnyLayer = false;
        int maxW = 0;
        int maxH = 0;

        for (JsonElement layerEl : layers) {
            if (!layerEl.isJsonObject()) continue;
            sawAnyLayer = true;
            JsonObject layerObj = layerEl.getAsJsonObject();
            if (!getBoolean(layerObj, "visible", true)) continue;

            float opacity = readLayerOpacity(layerObj);
            if (opacity <= 0.0f) continue;

            String src = getString(layerObj, "data_url", getString(layerObj, "source", ""));
            byte[] bytes = decodeDataUrl(src, getString(layerObj, "name", "layer"));
            if (bytes == null) bytes = resolveExternalTexture(layerObj, sourceDir);
            if (bytes == null) continue;

            BufferedImage img;
            try {
                img = ImageIO.read(new ByteArrayInputStream(bytes));
            } catch (IOException e) {
                continue;
            }
            if (img == null) continue;

            int ox = 0, oy = 0;
            JsonElement offsetEl = layerObj.get("offset");
            if (offsetEl != null && offsetEl.isJsonArray() && offsetEl.getAsJsonArray().size() >= 2) {
                JsonArray off = offsetEl.getAsJsonArray();
                if (off.get(0).isJsonPrimitive() && off.get(0).getAsJsonPrimitive().isNumber()) ox = (int) Math.round(off.get(0).getAsDouble());
                if (off.get(1).isJsonPrimitive() && off.get(1).getAsJsonPrimitive().isNumber()) oy = (int) Math.round(off.get(1).getAsDouble());
            }

            maxW = Math.max(maxW, ox + img.getWidth());
            maxH = Math.max(maxH, oy + img.getHeight());
            loaded.add(new LoadedLayer(img, opacity, ox, oy));
        }

        if (!sawAnyLayer) return null;

        Integer explicitW = getInt(parentObj, "width");
        Integer explicitH = getInt(parentObj, "height");
        int canvasW = (explicitW != null && explicitW > 0) ? explicitW : (maxW > 0 ? maxW : Math.max(1, fallbackWidth));
        int canvasH = (explicitH != null && explicitH > 0) ? explicitH : (maxH > 0 ? maxH : Math.max(1, fallbackHeight));

        if (loaded.isEmpty()) {
            // All layers were hidden or 0-opacity: emit a valid transparent PNG at canvas dimensions.
            BufferedImage empty = new BufferedImage(canvasW, canvasH, BufferedImage.TYPE_INT_ARGB);
            return encodePng(empty);
        }

        BufferedImage canvas = new BufferedImage(canvasW, canvasH, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = canvas.createGraphics();
        try {
            for (LoadedLayer layer : loaded) {
                g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, layer.opacity()));
                g.drawImage(layer.image(), layer.offsetX(), layer.offsetY(), null);
            }
        } finally {
            g.dispose();
        }
        return encodePng(canvas);
    }

    private static float readLayerOpacity(JsonObject layerObj) {
        JsonElement el = layerObj.get("opacity");
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) return 1.0f;
        double raw = el.getAsDouble();
        if (!Double.isFinite(raw) || raw <= 0.0) return 0.0f;
        // Blockbench stores opacity in [0, 100]; also accept fractional (0, 1] values gracefully.
        double normalized = raw > 1.0 ? Math.min(100.0, raw) / 100.0 : raw;
        return (float) Math.clamp(normalized, 0.0, 1.0);
    }

    private static byte[] encodePng(BufferedImage img) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(img, "png", out);
            return out.toByteArray();
        } catch (IOException e) {
            return BLANK_PNG;
        }
    }

    private static byte[] decodeDataUrl(String source, String name) {
        if (source == null || !source.startsWith("data:")) return null;
        int comma = source.indexOf(',');
        if (comma < 0) return null;
        try {
            return Base64.getMimeDecoder().decode(source.substring(comma + 1));
        } catch (IllegalArgumentException e) {
            LOGGER.log(Level.WARNING, "Texture '" + name + "' has invalid base64 data; ignoring data URL.", e);
            return null;
        }
    }

    private static byte[] resolveExternalTexture(JsonObject obj, Path sourceDir) {
        if (sourceDir == null) return null;

        List<String> candidates = new ArrayList<>(5);
        addIfNonBlank(candidates, getString(obj, "relative_path", null));
        addIfNonBlank(candidates, getString(obj, "path", null));
        String src = getString(obj, "source", null);
        if (src != null && !src.startsWith("data:")) addIfNonBlank(candidates, src);
        String name = getString(obj, "name", null);
        if (name != null && !name.isBlank()) {
            candidates.add(name);
            if (!name.toLowerCase(Locale.ROOT).endsWith(".png")) {
                candidates.add(name + ".png");
            }
        }

        for (String raw : candidates) {
            String normalized = raw.replace('\\', '/').trim();
            if (normalized.isEmpty()) continue;
            byte[] found = tryReadImageFile(sourceDir, normalized);
            if (found != null) return found;
        }
        return null;
    }

    private static byte[] tryReadImageFile(Path sourceDir, String candidatePath) {
        List<Path> pathsToTry = new ArrayList<>(3);
        try {
            Path p = Path.of(candidatePath);
            if (p.isAbsolute()) {
                pathsToTry.add(p.normalize());
                Path fileName = p.getFileName();
                if (fileName != null) pathsToTry.add(sourceDir.resolve(fileName).normalize());
            } else {
                pathsToTry.add(sourceDir.resolve(p).normalize());
            }
        } catch (InvalidPathException ignored) {
            return null;
        }

        for (Path candidate : pathsToTry) {
            if (!Files.isRegularFile(candidate)) continue;
            try {
                byte[] bytes = Files.readAllBytes(candidate);
                BufferedImage img = ImageIO.read(new ByteArrayInputStream(bytes));
                if (img == null) continue;
                // Keep original PNG bytes when already PNG; re-encode other image formats to PNG.
                if (isPng(bytes)) return bytes;
                return encodePng(img);
            } catch (IOException ignored) {
            }
        }
        return null;
    }

    private static boolean isPng(byte[] bytes) {
        return bytes.length >= 8
                && (bytes[0] & 0xFF) == 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4E && bytes[3] == 0x47
                && bytes[4] == 0x0D && bytes[5] == 0x0A && bytes[6] == 0x1A && bytes[7] == 0x0A;
    }

    private static void addIfNonBlank(List<String> list, String value) {
        if (value != null && !value.isBlank()) list.add(value);
    }

    private static JsonObject buildMcmeta(JsonObject textureObj, Map<String, JsonObject> mcmetas,
                                          int imgWidth, int imgHeight) {
        String uid = getString(textureObj, "uuid", null);
        if (uid != null && mcmetas != null && mcmetas.containsKey(uid)) {
            return mcmetas.get(uid);
        }

        JsonElement frameTime = textureObj.get("frame_time");
        JsonElement frameInterpolate = textureObj.get("frame_interpolate");

        Integer uvHeight = getInt(textureObj, "uv_height");
        Integer uvWidth = getInt(textureObj, "uv_width");
        Integer textureHeight = getInt(textureObj, "height");
        Integer textureWidth = getInt(textureObj, "width");

        int effectiveTotalH = imgHeight > 0 ? imgHeight : (textureHeight != null ? textureHeight : 0);
        int effectiveFrameH = (uvHeight != null && uvHeight > 0) ? uvHeight
                : (imgWidth > 0 ? imgWidth : (textureWidth != null ? textureWidth : 0));
        int frameCount = (effectiveFrameH > 0 && effectiveTotalH > effectiveFrameH)
                ? (effectiveTotalH / effectiveFrameH) : 0;

        boolean hsame = (uvHeight != null && textureHeight != null)
                ? uvHeight.intValue() == textureHeight.intValue()
                : frameCount <= 1;
        boolean wsame = uvWidth != null && textureWidth != null && uvWidth.intValue() == textureWidth.intValue();

        boolean hasValues = false;
        JsonObject animObj = new JsonObject();

        if (frameTime != null && frameTime.isJsonPrimitive() && frameTime.getAsJsonPrimitive().isNumber()) {
            hasValues = true;
            animObj.add("frametime", frameTime.deepCopy());
        }

        if (frameInterpolate != null && frameInterpolate.isJsonPrimitive() && frameInterpolate.getAsJsonPrimitive().isBoolean()) {
            hasValues = true;
            animObj.addProperty("interpolate", frameInterpolate.getAsBoolean());
        }

        String frameOrderType = getString(textureObj, "frame_order_type", "loop").trim().toLowerCase(Locale.ROOT);
        JsonArray frames = null;
        if (frameOrderType.equals("backwards")) {
            if (frameCount > 1) {
                frames = new JsonArray();
                for (int f = frameCount - 1; f >= 0; f--) frames.add(f);
            }
        } else if (frameOrderType.equals("pingpong") || frameOrderType.equals("bounce")) {
            if (frameCount > 1) {
                frames = new JsonArray();
                for (int f = 0; f < frameCount; f++) frames.add(f);
                for (int f = frameCount - 2; f >= 1; f--) frames.add(f);
            }
        } else if (frameOrderType.equals("custom")) {
            frames = parseCustomFrameOrder(textureObj.get("frame_order"));
        } else {
            // If frame_order_type wasn't explicitly set to "loop" but frame_order is non-empty, honor it.
            if (!textureObj.has("frame_order_type")) {
                frames = parseCustomFrameOrder(textureObj.get("frame_order"));
            }
        }

        boolean hasExplicitFrames = frames != null && !frames.isEmpty();
        if (hasExplicitFrames) {
            animObj.add("frames", frames);
            hasValues = true;
        }

        if (hasValues && (!hsame || !wsame || hasExplicitFrames)) {
            JsonObject mcmeta = new JsonObject();
            mcmeta.add("animation", animObj);
            return mcmeta;
        }
        return null;
    }

    private static JsonArray parseCustomFrameOrder(JsonElement frameOrderEl) {
        if (frameOrderEl == null || frameOrderEl.isJsonNull()) return null;
        JsonArray frames = new JsonArray();
        if (frameOrderEl.isJsonArray()) {
            for (JsonElement el : frameOrderEl.getAsJsonArray()) {
                if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber()) {
                    int idx = el.getAsInt();
                    if (idx >= 0) frames.add(idx);
                } else if (el.isJsonObject()) {
                    frames.add(el.deepCopy());
                }
            }
        } else if (frameOrderEl.isJsonPrimitive() && frameOrderEl.getAsJsonPrimitive().isString()) {
            String raw = frameOrderEl.getAsString().trim();
            if (raw.isEmpty()) return null;
            for (String token : raw.split("[\\s,;]+")) {
                if (token.isEmpty()) continue;
                try {
                    int idx = Integer.parseInt(token);
                    if (idx >= 0) frames.add(idx);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return frames.isEmpty() ? null : frames;
    }

    private static int detectTextureLightEmission(JsonObject textureObj, String name) {
        Integer explicit = getInt(textureObj, "light_emission");
        if (explicit != null) return Math.clamp(explicit, 0, 15);

        String renderMode = getString(textureObj, "render_mode", "").trim().toLowerCase(Locale.ROOT);
        if (renderMode.equals("emissive")) return 15;

        if (name != null) {
            String stem = name.trim().toLowerCase(Locale.ROOT);
            if (stem.endsWith(".png")) stem = stem.substring(0, stem.length() - 4);
            if (stem.endsWith("_e") || stem.endsWith("_emissive")) return 15;
        }
        return 0;
    }

    private static String getString(JsonObject obj, String key, String defaultValue) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()
                ? el.getAsString() : defaultValue;
    }

    private static Integer getInt(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber()
                ? el.getAsInt() : null;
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
}
