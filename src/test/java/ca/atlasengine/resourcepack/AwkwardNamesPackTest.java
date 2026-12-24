package ca.atlasengine.resourcepack;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A model whose folder, file, bones, states and texture ids use capitals, spaces, accents,
 * punctuation and names that only differ by case must still compile to a pack the client loads.
 */
class AwkwardNamesPackTest {
    private static final String MODEL = "Weird Mödel (v2)/My Mob!.bbmodel";
    private static final Pattern LEGAL = Pattern.compile("[a-z0-9/._-]+");
    private static final Map<String, String> BONES = Map.of(
            "left_leg", "Left Leg",
            "right_leg", "left leg",
            "left_arm", "Bras gauche é",
            "right_arm", "Arm/R:1",
            "head", "Head",
            "body", "骨",
            "nose", "..");

    @TempDir
    static Path dir;
    static Path pack;
    static JsonObject mappings;
    /** custom model data number -> item model reference */
    static final Map<Integer, String> dispatch = new HashMap<>();

    @BeforeAll
    static void compile() throws IOException {
        Path source = Path.of("src/test/resources/bbmodel/tuff_golem.bbmodel");
        JsonObject model = JsonParser.parseString(Files.readString(source, StandardCharsets.UTF_8)).getAsJsonObject();
        renameBones(model);
        for (JsonElement texture : model.getAsJsonArray("textures")) {
            JsonObject t = texture.getAsJsonObject();
            if ("4".equals(t.get("id").getAsString())) t.addProperty("id", "Eyes Closed");
        }

        Path input = dir.resolve("in");
        Path file = input.resolve(MODEL);
        Files.createDirectories(file.getParent());
        Files.writeString(file, model.toString(), StandardCharsets.UTF_8);
        Files.writeString(file.resolveSibling(file.getFileName() + ".states"), """
                {"Eyes Closed": {"Head": "tuff_golem_eyes_closed.png"},
                 "eyes closed": {"Head": "tuff_golem_animated.png"},
                 "Hit": {"Head": "tuff_golem_animated.png"}}""", StandardCharsets.UTF_8);
        // Two files whose names only differ by case.
        Path gem = Path.of("src/test/resources/bbmodel/gem_golem.bbmodel");
        Files.copy(gem, input.resolve("Gem Golem.bbmodel"));
        Files.copy(gem, input.resolve("gem golem.bbmodel"));

        pack = dir.resolve("pack");
        var config = PackBuilder.generate(input, pack, dir.resolve("models"));
        mappings = JsonParser.parseString(config.modelMappings()).getAsJsonObject();

        try (var items = Files.list(pack.resolve("assets/minecraft/items"))) {
            for (Path item : items.toList()) {
                JsonObject root = JsonParser.parseString(Files.readString(item)).getAsJsonObject();
                for (JsonElement entry : root.getAsJsonObject("model").getAsJsonArray("entries")) {
                    JsonObject e = entry.getAsJsonObject();
                    dispatch.put(e.get("threshold").getAsInt(), e.getAsJsonObject("model").get("model").getAsString());
                }
            }
        }
    }

    private static void renameBones(JsonElement node) {
        if (node.isJsonArray()) {
            for (JsonElement child : node.getAsJsonArray()) renameBones(child);
        } else if (node.isJsonObject()) {
            JsonObject object = node.getAsJsonObject();
            JsonElement name = object.get("name");
            boolean bone = object.has("children") || object.has("keyframes")
                    || (object.has("origin") && !object.has("from"));
            if (bone && name != null && name.isJsonPrimitive() && BONES.containsKey(name.getAsString())) {
                object.addProperty("name", BONES.get(name.getAsString()));
            }
            for (var entry : object.entrySet()) renameBones(entry.getValue());
        }
    }

    private static Path modelFile(String reference) {
        String[] parts = reference.split(":", 2);
        return pack.resolve("assets").resolve(parts[0]).resolve("models").resolve(parts[1] + ".json");
    }

    private static String boneModel(String bone, String state) {
        JsonObject entry = mappings.getAsJsonObject(MODEL + "/" + bone);
        assertNotNull(entry, "no mapping for bone " + bone);
        JsonElement id = entry.getAsJsonObject("id").get(state);
        assertNotNull(id, "bone " + bone + " has no state " + state);
        String reference = dispatch.get(id.getAsInt());
        assertNotNull(reference, "no item model for " + bone + " in state " + state);
        return reference;
    }

    @Test
    void everyPackFileHasALegalResourcePath() throws IOException {
        try (var files = Files.walk(pack.resolve("assets"))) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                String path = pack.resolve("assets").relativize(file).toString().replace('\\', '/');
                assertTrue(LEGAL.matcher(path).matches(), "illegal pack path: " + path);
            }
        }
    }

    @Test
    void everyItemModelAndTextureReferenceResolves() throws IOException {
        assertFalse(dispatch.isEmpty());
        for (String reference : dispatch.values()) {
            Path file = modelFile(reference);
            assertTrue(Files.isRegularFile(file), "missing item model " + reference);
        }
        try (var files = Files.walk(pack.resolve("assets/worldseed/models"))) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                JsonObject textures = JsonParser.parseString(Files.readString(file)).getAsJsonObject().getAsJsonObject("textures");
                for (var texture : textures.entrySet()) {
                    String[] parts = texture.getValue().getAsString().split(":", 2);
                    Path image = pack.resolve("assets").resolve(parts[0]).resolve("textures").resolve(parts[1] + ".png");
                    assertTrue(Files.isRegularFile(image), file + " refers to missing texture " + texture.getValue());
                }
            }
        }
    }

    @Test
    void bonesKeepTheirOwnNamesInTheMappings() {
        for (String bone : BONES.values()) {
            // "骨" (body) and ".." (nose) hold cubes too, so every renamed bone must be mapped
            assertNotNull(mappings.getAsJsonObject(MODEL + "/" + bone), "no mapping for bone " + bone);
        }
    }

    @Test
    void bonesWhoseNamesCleanUpToTheSameTextGetSeparateFiles() throws IOException {
        Set<String> references = new HashSet<>();
        for (String bone : BONES.values()) {
            assertTrue(references.add(boneModel(bone, "normal")), "bone " + bone + " shares a file with another bone");
        }
        JsonArray upper = JsonParser.parseString(Files.readString(modelFile(boneModel("Left Leg", "normal"))))
                .getAsJsonObject().getAsJsonArray("elements");
        JsonArray lower = JsonParser.parseString(Files.readString(modelFile(boneModel("left leg", "normal"))))
                .getAsJsonObject().getAsJsonArray("elements");
        assertNotEquals(upper, lower, "the two legs must keep their own geometry");
    }

    @Test
    void statesWhoseNamesClashGetSeparateFolders() {
        List<String> states = List.of("normal", "hit", "Eyes Closed", "eyes closed", "Hit");
        Set<String> references = new HashSet<>();
        for (String state : states) {
            assertTrue(references.add(boneModel("Head", state)), "state " + state + " shares a file with another state");
        }
        assertTrue(boneModel("Head", "normal").endsWith("/normal/head"));
        assertTrue(boneModel("Head", "hit").endsWith("/hit/head"));
    }

    @Test
    void modelsWhoseFileNamesOnlyDifferByCaseGetSeparateFolders() {
        String upper = dispatch.get(mappings.getAsJsonObject("Gem Golem.bbmodel/face").getAsJsonObject("id").get("normal").getAsInt());
        String lower = dispatch.get(mappings.getAsJsonObject("gem golem.bbmodel/face").getAsJsonObject("id").get("normal").getAsInt());
        assertNotEquals(upper, lower);
    }

    @Test
    void legalNamesAreLeftAlone() {
        ResourceNames names = ResourceNames.paths();
        assertEquals("clockwork/ticktick.bbmodel", names.of("clockwork/ticktick.bbmodel"));
        assertEquals("gem_golem.bbmodel", names.of("gem_golem.bbmodel"));
    }

    @Test
    void namesAreStableAndNeverShared() {
        ResourceNames names = ResourceNames.segments();
        assertEquals("left_leg", names.of("Left Leg"));
        assertEquals("left_leg_2", names.of("left leg"));
        assertEquals("left_leg", names.of("Left Leg"));
        assertEquals("left_leg_3", names.of("left_leg"));
        assertEquals("__", names.of(".."));
        assertEquals("_", names.of(""));
        assertEquals("a_b", names.of("a/b"));
        assertEquals("a/b_c", ResourceNames.path("A\\b c"));
    }
}
