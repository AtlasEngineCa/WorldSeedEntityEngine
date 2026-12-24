package ca.atlasengine.resourcepack.multipart.parser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Vec;
import ca.atlasengine.multipart.ModelEngine;
import ca.atlasengine.resourcepack.ResourceNames;
import ca.atlasengine.resourcepack.multipart.generator.ModelGenerator;
import ca.atlasengine.resourcepack.multipart.generator.TextureGenerator;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

@org.jetbrains.annotations.ApiStatus.Internal
public class ModelParser {

    private static final class ParseContext {
        final Map<String, MappingEntry> mappings = new LinkedHashMap<>();
        final List<JsonObject> entries = new ArrayList<>();
        final ResourceNames modelPaths = ResourceNames.paths();
        final Map<String, ModelNames> names = new HashMap<>();
        int index = 0;

        ModelNames names(ModelGenerator.BBEntityModel model) {
            return names.computeIfAbsent(model.id(), id -> new ModelNames(modelPaths.of(id), model));
        }
    }

    /** The pack names of one model: its folder, and its bones, states and textures inside it. */
    private static final class ModelNames {
        final String path;
        final ResourceNames bones = ResourceNames.segments();
        final ResourceNames states = ResourceNames.segments();
        final ResourceNames textures = ResourceNames.segments();

        ModelNames(String path, ModelGenerator.BBEntityModel model) {
            this.path = path;
            // The built-in states keep their names; the others are claimed in a fixed order so a
            // clash between two of them always resolves the same way.
            states.of(TextureState.NORMAL.name());
            states.of(TextureState.HIT.name());
            model.additionalStates().states.keySet().stream().sorted().forEach(states::of);
        }
    }

    private static JsonObject display(Point offset) {
        JsonArray translationHead = new JsonArray();
        translationHead.add(offset.x() * -4);
        translationHead.add(offset.y() * 4 - 6.5);
        translationHead.add(offset.z() * -4);

        JsonArray translationDisplay = new JsonArray();
        translationDisplay.add(offset.x() * -4);
        translationDisplay.add(offset.y() * 4);
        translationDisplay.add(offset.z() * -4);

        JsonArray translationArm = new JsonArray();
        translationArm.add(offset.x() * -4 - 1);
        translationArm.add(offset.z() * 4 - 2);
        translationArm.add(offset.y() * 4 + 10);

        JsonArray scaleHead = new JsonArray();
        scaleHead.add(-4);
        scaleHead.add(4);
        scaleHead.add(-4);

        JsonArray scaleArm = new JsonArray();
        scaleArm.add(4);
        scaleArm.add(4);
        scaleArm.add(4);

        JsonArray rotationArm = new JsonArray();
        rotationArm.add(90);
        rotationArm.add(180);
        rotationArm.add(0);

        JsonObject head = new JsonObject();
        head.add("translation", translationHead);
        head.add("scale", scaleHead);

        JsonObject arm = new JsonObject();
        arm.add("rotation", rotationArm);
        arm.add("translation", translationArm);
        arm.add("scale", scaleArm);

        JsonObject display = new JsonObject();
        display.add("translation", translationDisplay);
        display.add("scale", scaleHead.deepCopy());

        JsonObject result = new JsonObject();
        result.add("head", head);
        result.add("thirdperson_righthand", arm);
        result.add("fixed", display);
        return result;
    }

    public static Optional<Point> getPos(JsonArray pivot) {
        if (pivot == null || pivot.size() < 3) return Optional.empty();
        return Optional.of(new Vec(pivot.get(0).getAsDouble(), pivot.get(1).getAsDouble(), pivot.get(2).getAsDouble()));
    }

    public static ModelEngineFiles parse(Collection<ModelGenerator.BBEntityModel> data, Path modelPathMobs) throws IOException {
        List<ModelFile> models = new ArrayList<>();
        ParseContext ctx = new ParseContext();

        for (var folder : data) {
            models.addAll(createFiles(ctx, folder, modelPathMobs));
        }

        JsonObject model = new JsonObject();
        model.addProperty("type", "range_dispatch");
        model.addProperty("property", "custom_model_data");
        model.add("entries", entriesToJson(ctx));

        JsonObject modelFallback = new JsonObject();
        modelFallback.addProperty("type", "model");
        modelFallback.addProperty("model", "minecraft:item/" + ModelEngine.getModelMaterial().key().value().toLowerCase(Locale.ROOT));
        model.add("fallback", modelFallback);

        JsonObject itemFile = new JsonObject();
        itemFile.add("model", model);

        return new ModelEngineFiles(mappingsToJson(ctx), itemFile, models);
    }

    private static Map<String, JsonObject> createIndividualModels(ParseContext ctx, List<Bone> bones, int textureWidth, int textureHeight, ModelGenerator.BBEntityModel bbModel, JsonObject builtTextures, JsonArray textureSize, TextureState state) {
        HashMap<String, JsonObject> modelInfo = new HashMap<>();
        ModelNames names = ctx.names(bbModel);

        for (Bone bone : bones) {
            String boneName = bone.name;

            List<Element> elements = new ArrayList<>();
            double cubeMinX = 100000;
            double cubeMinY = 100000;
            double cubeMinZ = 100000;

            double cubeMaxX = -100000;
            double cubeMaxY = -100000;
            double cubeMaxZ = -100000;

            boolean hasTexturedCube = false;
            for (Cube cube : bone.cubes) {
                if (cube.uv.isEmpty()) continue;
                hasTexturedCube = true;
                Point cubeOrigin = cube.origin;
                Point cubeSize = cube.size;

                cubeMinX = Math.min(cubeMinX, cubeOrigin.x());
                cubeMinY = Math.min(cubeMinY, cubeOrigin.y());
                cubeMinZ = Math.min(cubeMinZ, cubeOrigin.z());

                cubeMaxX = Math.max(cubeMaxX, cubeOrigin.x() + cubeSize.x());
                cubeMaxY = Math.max(cubeMaxY, cubeOrigin.y() + cubeSize.y());
                cubeMaxZ = Math.max(cubeMaxZ, cubeOrigin.z() + cubeSize.z());
            }

            if (!hasTexturedCube) continue;

            final Point cubeMid = new Vec((cubeMaxX + cubeMinX) / 2 - 8, (cubeMaxY + cubeMinY) / 2 - 8, (cubeMaxZ + cubeMinZ) / 2 - 8);
            final Point trueMid = bone.pivot.mul(-1, 1, 1).sub(8, 8, 8);
            final Point midOffset = cubeMid.sub(trueMid);

            final Point cubeDiff = new Vec(trueMid.x() - cubeMinX + 16, trueMid.y() - cubeMinY + 16, trueMid.z() - cubeMinZ + 16);

            for (Cube cube : bone.cubes()) {
                if (cube.uv.isEmpty()) continue;
                Point cubePivot = new Vec(-(cube.pivot().x() + cubeMid.x()), cube.pivot.y() - cubeMid.y(), cube.pivot.z() - cubeMid.z());
                Point cubeSize = cube.size;
                Point cubeOrigin = cube.origin;

                Point cubeFrom = new Vec(cubeOrigin.x() - cubeMid.x(), cubeOrigin.y() - cubeMid.y(), cubeOrigin.z() - cubeMid.z());
                Point cubeTo = new Vec(cubeFrom.x() + cubeSize.x(), cubeFrom.y() + cubeSize.y(), cubeFrom.z() + cubeSize.z());

                Point cubeRotation = new Vec(-cube.rotation.x(), -cube.rotation.y(), cube.rotation.z());
                HashMap<TextureFace, UV> uvs = new HashMap<>();

                for (TextureFace face : cube.uv.keySet()) {
                    UV newUv = convertUV(cube.uv.get(face), textureWidth, textureHeight, face == TextureFace.up || face == TextureFace.down);
                    uvs.put(face, newUv);
                }

                RotationInfo rotationInfo = new RotationInfo(cubeRotation, cubePivot);
                Element newElement = new Element(cubeFrom, cubeTo, uvs, rotationInfo, cube.shade, cube.lightEmission);
                elements.add(newElement);
            }

            // Everything below is per bone and loop-invariant; a bone without cubes produces no model.
            if (elements.isEmpty()) continue;

            String mappingKey = bbModel.id() + "/" + boneName;
            if (!ctx.mappings.containsKey(mappingKey) || ctx.mappings.get(mappingKey).map.get(state.name()) == null) {
                var item =
                        new ItemId(
                                bbModel.id(),
                                boneName,
                                new Vec(cubeMinX + cubeDiff.x() - 8, cubeMinY + cubeDiff.y() - 8, cubeMinZ + cubeDiff.z() - 8),
                                cubeDiff,
                                ++ctx.index
                        );

                ctx.mappings.computeIfAbsent(mappingKey, _ -> new MappingEntry(new LinkedHashMap<>(), item.offset, item.diff))
                        .map.put(state.name(), item.id);
                ctx.entries.add(createEntry(item.id, names.path, names.states.of(state.name()), names.bones.of(item.bone)));
            }

            JsonObject boneInfo = new JsonObject();
            boneInfo.add("textures", builtTextures.deepCopy());
            boneInfo.add("elements", elementsToJson(elements));
            boneInfo.add("texture_size", textureSize.deepCopy());
            boneInfo.add("display", display(midOffset));
            modelInfo.put(names.bones.of(boneName) + ".json", boneInfo);
        }

        return modelInfo;
    }

    private static ModelFile generateModelFile(ParseContext ctx, TextureState state, ModelGenerator.BBEntityModel bbModel, List<Bone> bones, JsonArray textureSize, int textureWidth, int textureHeight) throws IOException {
        Map<String, byte[]> textures = new LinkedHashMap<>();
        Map<String, String> textureFiles = new LinkedHashMap<>();
        ModelNames names = ctx.names(bbModel);
        String path = names.path + "/" + names.states.of(state.name());

        JsonObject modelTextureJson = new JsonObject();
        for (Map.Entry<String, TextureGenerator.TextureData> t : bbModel.textures().entrySet()) {
            String textureFile = names.textures.of(t.getKey());
            textureFiles.put(t.getKey(), textureFile);
            modelTextureJson.addProperty(t.getKey(), "worldseed:item/" + path + "/" + textureFile);

            byte[] textureByte = t.getValue().value();
            if (state.isIdentity()) {
                textures.put(t.getKey(), textureByte);
            } else {
                BufferedImage texture = ImageIO.read(new BufferedInputStream(new ByteArrayInputStream(textureByte)));
                if (texture == null) {
                    textures.put(t.getKey(), textureByte);
                } else {
                    BufferedImage stateTexture = state.multiplyColour(texture);
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    ImageIO.write(stateTexture, "png", baos);
                    textures.put(t.getKey(), baos.toByteArray());
                }
            }
        }

        Map<String, JsonObject> modelInfo = createIndividualModels(ctx, bones, textureWidth, textureHeight, bbModel, modelTextureJson, textureSize, state);

        return new ModelFile(modelInfo, textures, bbModel.id(), state, textureWidth, textureHeight, path, textureFiles);
    }

    private static List<ModelFile> createFiles(ParseContext ctx, ModelGenerator.BBEntityModel bbModel, Path modelPathMobs) throws IOException {
        List<ModelFile> res = new ArrayList<>();

        int textureHeight = 16;
        int textureWidth = 16;

        JsonObject modelGeoFile = bbModel.geo().getAsJsonArray("minecraft:geometry").get(0).getAsJsonObject();

        JsonArray bonesJson = getArray(modelGeoFile, "bones");
        JsonObject description = getObject(modelGeoFile, "description");

        if (description != null) {
            textureHeight = getInt(description, "texture_height", 16);
            textureWidth = getInt(description, "texture_width", 16);
        }

        JsonArray textureSize = new JsonArray();
        textureSize.add(textureWidth);
        textureSize.add(textureHeight);

        List<Bone> bones = new ArrayList<>();

        if (bonesJson != null) {
            for (JsonElement boneValue : bonesJson) {
                if (!boneValue.isJsonObject()) continue;
                JsonObject bone = boneValue.getAsJsonObject();
                JsonArray cubesArr = getArray(bone, "cubes");
                if (cubesArr == null) continue;
                String name = getString(bone, "name", null);
                if (name == null) continue;
                Point bonePivot = getPos(getArray(bone, "pivot")).orElse(Vec.ZERO);

                List<Cube> cubes = new ArrayList<>();
                for (JsonElement cubeValue : cubesArr) {
                    if (!cubeValue.isJsonObject()) continue;
                    JsonObject cubeJson = cubeValue.getAsJsonObject();
                    Optional<Point> origin = getPos(getArray(cubeJson, "origin"));
                    Optional<Point> size = getPos(getArray(cubeJson, "size"));
                    Optional<Point> pivot = getPos(getArray(cubeJson, "pivot"));
                    Optional<Point> rotation = getPos(getArray(cubeJson, "rotation"));

                    Map<TextureFace, UV> uv = getUV(getObject(cubeJson, "uv"));
                    boolean shade = getBoolean(cubeJson, "shade", true);
                    int lightEmission = Math.clamp(getInt(cubeJson, "light_emission", 0), 0, 15);

                    if (origin.isPresent() && size.isPresent()) {
                        Cube cube = new Cube(origin.get().withX(-origin.get().x() - size.get().x()), size.get(), pivot.orElse(Vec.ZERO), rotation.orElse(Vec.ZERO), uv, shade, lightEmission);
                        cubes.add(cube);
                    }
                }

                if (!cubes.isEmpty()) {
                    bones.add(new Bone(name, cubes, bonePivot));
                }
            }
        }

        ModelFile normalModelFile = null;
        for (var state : List.of(TextureState.HIT, TextureState.NORMAL)) {
            var modelFile = generateModelFile(ctx, state, bbModel, bones, textureSize, textureWidth, textureHeight);
            res.add(modelFile);
            if (state == TextureState.NORMAL) normalModelFile = modelFile;
        }

        if (normalModelFile != null) {
            ModelNames names = ctx.names(bbModel);
            for (var substate : bbModel.additionalStates().states.entrySet()) {
                for (var subBone : substate.getValue().boneTextureMappings().entrySet()) {
                    if (subBone.getValue() == null) continue;
                    JsonObject modelTextureJson = new JsonObject();

                    for (var t : normalModelFile.textures.keySet()) {
                        modelTextureJson.addProperty(t, "worldseed:item/" + normalModelFile.path() + "/" + names.textures.of(subBone.getValue()));
                    }

                    var subbones = bones.stream()
                            .filter(bone -> subBone.getKey().equals(bone.name))
                            .toList();

                    var toWrite = createIndividualModels(ctx, subbones, textureWidth, textureHeight, bbModel, modelTextureJson, textureSize, substate.getValue().state());

                    for (var w : toWrite.entrySet()) {
                        Path target = modelPathMobs.resolve(names.path).resolve(names.states.of(substate.getKey())).resolve(w.getKey());
                        Files.createDirectories(target.getParent());
                        Files.writeString(target, w.getValue().toString(), StandardCharsets.UTF_8);
                    }
                }
            }
        }

        return res;
    }

    static UV convertUV(UV uv, int width, int height, boolean inverse) {
        double safeWidth = width > 0 ? width : 16.0;
        double safeHeight = height > 0 ? height : 16.0;
        double sx = uv.x1 * (16.0 / safeWidth);
        double sy = uv.y1 * (16.0 / safeHeight);
        double ex = uv.x2 * (16.0 / safeWidth);
        double ey = uv.y2 * (16.0 / safeHeight);

        double minU = clampModelUv(sx);
        double minV = clampModelUv(sy);
        double maxU = clampModelUv(sx + ex);
        double maxV = clampModelUv(sy + ey);

        // Minecraft 26.2+ inspects the pixels covered by every face while baking its
        // translucency. UVs outside the texture now throw from NativeImage instead of
        // being tolerated, which rejects the carrier item's entire range_dispatch model.
        // Blockbench can emit slightly overflowing UVs (and much larger ones for helper
        // cubes), so keep every generated endpoint inside the model texture.
        if (inverse)
            return new UV(maxU, maxV, minU, minV, uv.texture, uv.rotation);
        return new UV(minU, minV, maxU, maxV, uv.texture, uv.rotation);
    }

    private static double clampModelUv(double value) {
        return Math.max(0.0, Math.min(16.0, value));
    }

    private static JsonObject mappingsToJson(ParseContext ctx) {
        JsonObject res = new JsonObject();

        for (Map.Entry<String, MappingEntry> entry : ctx.mappings.entrySet()) {
            res.add(entry.getKey(), entry.getValue().asJson());
        }

        return res;
    }

    private static JsonObject entrySetToJson(Map<String, Integer> map) {
        JsonObject res = new JsonObject();

        for (Map.Entry<String, Integer> entry : map.entrySet()) {
            res.addProperty(entry.getKey(), entry.getValue());
        }

        return res;
    }

    private static JsonArray entriesToJson(ParseContext ctx) {
        JsonArray entries = new JsonArray();
        for (JsonObject entry : ctx.entries) {
            entries.add(entry);
        }

        return entries;
    }

    private static JsonArray elementsToJson(List<Element> elements) {
        JsonArray res = new JsonArray();

        for (Element element : elements) {
            res.add(element.asJson());
        }

        return res;
    }

    private static JsonObject facesAsJson(Map<TextureFace, UV> faces) {
        JsonObject res = new JsonObject();
        for (var entry : faces.entrySet()) {
            res.add(entry.getKey().name(), entry.getValue().asJson());
        }

        return res;
    }

    private static JsonArray pointAsJson(Point from) {
        JsonArray res = new JsonArray();
        res.add(Math.round(from.x() * 10000) / 10000.0);
        res.add(Math.round(from.y() * 10000) / 10000.0);
        res.add(Math.round(from.z() * 10000) / 10000.0);
        return res;
    }

    private static Map<TextureFace, UV> getUV(JsonObject uv) {
        Map<TextureFace, UV> res = new HashMap<>();
        if (uv == null) return res;

        for (TextureFace face : TextureFace.values()) {
            String faceName = face.name().toLowerCase(Locale.ROOT);

            JsonObject faceJson = getObject(uv, faceName);
            if (faceJson == null) continue;
            JsonArray faceUv = getArray(faceJson, "uv");
            JsonArray faceSize = getArray(faceJson, "uv_size");
            if (faceUv == null || faceSize == null) continue;
            String texture = getString(faceJson, "texture", "#0");
            int rotation = getInt(faceJson, "rotation", 0);

            res.put(face, new UV(faceUv.get(0).getAsDouble(), faceUv.get(1).getAsDouble(), faceSize.get(0).getAsDouble(), faceSize.get(1).getAsDouble(), texture, rotation));
        }

        return res;
    }

    /** {@code name}, {@code state} and {@code bone} are pack names, already made legal. */
    private static JsonObject createEntry(int threshold, String name, String state, String bone) {
        JsonObject model = new JsonObject();
        model.addProperty("type", "model");
        model.addProperty("model", "worldseed:mobs/" + name + "/" + state + "/" + bone);

        JsonObject entry = new JsonObject();
        entry.addProperty("threshold", threshold);
        entry.add("model", model);

        return entry;
    }

    private static String getString(JsonObject obj, String key, String defaultValue) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()
                ? el.getAsString() : defaultValue;
    }

    private static int getInt(JsonObject obj, String key, int defaultValue) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber()
                ? el.getAsInt() : defaultValue;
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

    private enum TextureFace {
        north,
        east,
        south,
        west,
        up,
        down
    }

    public record TextureState(double r, double g, double b, double ar, double ag, double ab, String name) {
        public static final TextureState NORMAL = new TextureState(1.0, 1.0, 1.0, 0, 0, 0, "normal");
        public static final TextureState HIT = new TextureState(0.7, 0.7, 0.7, 255, 0, 0, "hit");

        boolean isIdentity() {
            return r == 1.0 && g == 1.0 && b == 1.0 && ar == 0.0 && ag == 0.0 && ab == 0.0;
        }

        BufferedImage multiplyColour(BufferedImage oldImg) {
            int width = oldImg.getWidth();
            int height = oldImg.getHeight();
            BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);

            for (int i = 0; i < width; i++) {
                for (int j = 0; j < height; j++) {
                    int rgb = oldImg.getRGB(i, j);
                    double ir = (((rgb >> 16) & 0xFF) * r);
                    double ig = (((rgb >> 8) & 0xFF) * g);
                    double ib = ((rgb & 0xFF) * b);
                    int ia = (rgb >> 24) & 0xFF;

                    int lerpR = Math.clamp((int) (ir + ar * (1 - r)), 0, 255);
                    int lerpG = Math.clamp((int) (ig + ag * (1 - g)), 0, 255);
                    int lerpB = Math.clamp((int) (ib + ab * (1 - b)), 0, 255);

                    img.setRGB(i, j, (ia << 24) | (lerpR << 16) | (lerpG << 8) | lerpB);
                }
            }

            return img;
        }

    }

    /**
     * The files of one model in one state.
     *
     * @param bones        item models by file name
     * @param textures     texture images by texture id
     * @param path         folder of this model and state inside the pack, e.g. {@code my_mob.bbmodel/normal}
     * @param textureFiles file name (without extension) of each texture id
     */
    public record ModelFile(Map<String, JsonObject> bones, Map<String, byte[]> textures, String id, TextureState state,
                            int textureWidth, int textureHeight, String path, Map<String, String> textureFiles) {
    }

    public record ModelEngineFiles(JsonObject mappings, JsonObject binding, List<ModelFile> models) {
    }

    record Cube(Point origin, Point size, Point pivot, Point rotation, Map<TextureFace, UV> uv, boolean shade, int lightEmission) {
    }

    record Bone(String name, List<Cube> cubes, Point pivot) {
    }

    record ItemId(String name, String bone, Point offset, Point diff, int id) {
    }

    record MappingEntry(Map<String, Integer> map, Point offset, Point diff) {
        public JsonObject asJson() {
            JsonObject res = new JsonObject();

            res.add("id", entrySetToJson(map));
            res.add("offset", pointAsJson(offset));
            res.add("diff", pointAsJson(diff));

            return res;
        }
    }

    record UV(double x1, double y1, double x2, double y2, String texture, int rotation) {
        public JsonObject asJson() {
            JsonArray els = new JsonArray();
            els.add(x1);
            els.add(y1);
            els.add(x2);
            els.add(y2);

            JsonObject res = new JsonObject();
            res.add("uv", els);
            res.addProperty("texture", texture);
            if (rotation != 0) res.addProperty("rotation", rotation);
            return res;
        }
    }

    record RotationInfo(Point rotation, Point origin) {
        public JsonObject asJson() {
            JsonObject res = new JsonObject();
            res.addProperty("x", rotation.x());
            res.addProperty("y", rotation.y());
            res.addProperty("z", rotation.z());
            res.add("origin", pointAsJson(origin));
            return res;
        }
    }

    record Element(Point from, Point to, Map<TextureFace, UV> faces, RotationInfo rotation, boolean shade, int lightEmission) {
        public JsonObject asJson() {
            JsonObject res = new JsonObject();
            res.add("from", pointAsJson(from));
            res.add("to", pointAsJson(to));
            res.add("faces", facesAsJson(faces));
            res.add("rotation", rotation.asJson());
            if (!shade) res.addProperty("shade", false);
            if (lightEmission > 0) res.addProperty("light_emission", Math.clamp(lightEmission, 0, 15));

            return res;
        }
    }
}
