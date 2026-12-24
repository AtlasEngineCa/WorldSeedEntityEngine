package ca.atlasengine.resourcepack;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import ca.atlasengine.multipart.ModelEngine;
import ca.atlasengine.resourcepack.multipart.generator.ModelGenerator;
import ca.atlasengine.resourcepack.multipart.generator.TextureGenerator;
import ca.atlasengine.resourcepack.multipart.parser.ModelParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

public class PackBuilder {

    /**
     * Command-line entry point, used by the {@code ca.atlasengine.wsee} Gradle plugin.
     * <p>
     * {@code PackBuilder <bbmodel dir> <output dir>} writes {@code resourcepack/},
     * {@code models/} and {@code model_mappings.json} into the output directory.
     */
    public static void main(String[] args) throws IOException {
        if (args.length != 2) {
            System.err.println("Usage: PackBuilder <bbmodel directory> <output directory>");
            System.exit(2);
        }
        Path output = Path.of(args[1]);
        ConfigJson config = generate(Path.of(args[0]), output.resolve("resourcepack"), output.resolve("models"));
        Files.writeString(output.resolve("model_mappings.json"), config.modelMappings(), StandardCharsets.UTF_8);
    }

    public static ConfigJson generate(Path bbmodel, Path resourcepack, Path modelDataPath) throws IOException {
        Files.createDirectories(resourcepack);
        Files.createDirectories(modelDataPath);

        List<Model> entityModels = recursiveFileSearch(bbmodel, bbmodel, new HashSet<>());

        Path texturePathMobs = resourcepack.resolve("assets/worldseed/textures/item/");
        Path modelPathMobs = resourcepack.resolve("assets/worldseed/models/mobs/");
        Path baseModelPath = resourcepack.resolve("assets/minecraft/items/");

        Files.createDirectories(texturePathMobs);
        Files.createDirectories(modelPathMobs);
        Files.createDirectories(baseModelPath);
        Files.createDirectories(resourcepack.resolve("assets/minecraft/models/"));

        JsonObject modelMappings = writeCustomModels(entityModels, modelDataPath, texturePathMobs, modelPathMobs, baseModelPath);
        bundleSounds(bbmodel, entityModels, resourcepack);
        bundleParticles(bbmodel, modelDataPath);

        return new ConfigJson(modelMappings.toString());
    }

    private static void bundleSounds(Path bbmodelRoot, List<Model> entityModels, Path resourcepack) throws IOException {
        Map<String, byte[]> sounds = new LinkedHashMap<>();
        // 1. Collect standalone .ogg files inside the bbmodel source tree
        try (Stream<Path> walk = Files.walk(bbmodelRoot)) {
            for (Path file : walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".ogg"))
                    .sorted().toList()) {
                String fname = file.getFileName().toString();
                String eventName = ResourceNames.segment(fname.substring(0, fname.length() - 4));
                sounds.putIfAbsent(eventName, Files.readAllBytes(file));
            }
        }
        // 2. Collect embedded base64 audio entries from .bbmodel "sounds" arrays if present
        for (Model m : entityModels) {
            JsonElement parsed = JsonParser.parseString(m.data());
            if (!parsed.isJsonObject()) continue;
            JsonElement soundsEl = parsed.getAsJsonObject().get("sounds");
            if (soundsEl == null || !soundsEl.isJsonArray()) continue;
            for (JsonElement sEl : soundsEl.getAsJsonArray()) {
                if (!sEl.isJsonObject()) continue;
                JsonObject so = sEl.getAsJsonObject();
                String name = so.has("name") && so.get("name").isJsonPrimitive() ? so.get("name").getAsString() : null;
                String source = so.has("source") && so.get("source").isJsonPrimitive() ? so.get("source").getAsString() : null;
                if (name == null || source == null || !source.startsWith("data:")) continue;
                int comma = source.indexOf(',');
                if (comma < 0) continue;
                try {
                    byte[] bytes = Base64.getMimeDecoder().decode(source.substring(comma + 1));
                    String stem = name.toLowerCase(java.util.Locale.ROOT).endsWith(".ogg")
                            ? name.substring(0, name.length() - 4) : name;
                    sounds.putIfAbsent(ResourceNames.segment(stem), bytes);
                } catch (IllegalArgumentException ignored) {
                }
            }
        }
        if (sounds.isEmpty()) return;

        String ns = ModelEngine.getSoundNamespace();
        Path soundsDir = resourcepack.resolve("assets").resolve(ns).resolve("sounds");
        Files.createDirectories(soundsDir);

        JsonObject soundsJson = new JsonObject();
        Path soundsJsonPath = resourcepack.resolve("assets").resolve(ns).resolve("sounds.json");
        if (Files.isRegularFile(soundsJsonPath)) {
            JsonElement existing = JsonParser.parseString(Files.readString(soundsJsonPath, StandardCharsets.UTF_8));
            if (existing.isJsonObject()) soundsJson = existing.getAsJsonObject();
        }
        for (Map.Entry<String, byte[]> e : sounds.entrySet()) {
            Files.write(soundsDir.resolve(e.getKey() + ".ogg"), e.getValue());
            JsonObject entry = new JsonObject();
            JsonArray list = new JsonArray();
            list.add(ns + ":" + e.getKey());
            entry.add("sounds", list);
            soundsJson.add(e.getKey(), entry);
        }
        Files.writeString(soundsJsonPath, soundsJson.toString(), StandardCharsets.UTF_8);
    }

    private static void bundleParticles(Path bbmodelRoot, Path modelDataPath) throws IOException {
        List<Path> particleFiles;
        try (Stream<Path> walk = Files.walk(bbmodelRoot)) {
            particleFiles = walk.filter(Files::isRegularFile)
                    .filter(p -> {
                        String name = p.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
                        return name.endsWith(".particle.json") || name.equals("particle_atlas.json") || name.equals("gpu_atlas.json");
                    })
                    .sorted().toList();
        }
        if (particleFiles.isEmpty()) return;
        Path parent = modelDataPath.toAbsolutePath().getParent();
        if (parent == null) return;
        Path particlesOut = parent.resolve("particles");
        Files.createDirectories(particlesOut);
        for (Path pf : particleFiles) {
            Files.copy(pf, particlesOut.resolve(pf.getFileName().toString()), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static List<Model> recursiveFileSearch(Path rootPath, Path path, Set<Path> visitedRealDirs) throws IOException {
        Path realDir = path.toRealPath();
        if (!visitedRealDirs.add(realDir)) return List.of();

        List<Path> fileList;
        try (var fileStream = Files.list(path)) {
            fileList = fileStream.sorted(Comparator.comparing(p -> p.getFileName().toString())).toList();
        }

        List<Model> files = new java.util.ArrayList<>();
        List<Model> dirs = new java.util.ArrayList<>();
        for (Path entry : fileList) {
            if (Files.isRegularFile(entry) && entry.getFileName().toString().endsWith(".bbmodel")) {
                Path pathName = rootPath.relativize(entry);
                Path stateFile = path.resolve(entry.getFileName() + ".states");

                JsonObject additionalStates = null;
                if (Files.exists(stateFile)) {
                    try (var reader = Files.newBufferedReader(stateFile, StandardCharsets.UTF_8)) {
                        JsonElement parsed = JsonParser.parseReader(reader);
                        if (parsed != null && parsed.isJsonObject()) {
                            additionalStates = parsed.getAsJsonObject();
                        }
                    }
                }

                String modelName = pathName.toString().replace("\\", "/");
                files.add(new Model(Files.readString(entry, StandardCharsets.UTF_8), modelName, additionalStates, entry.getParent()));
            } else if (Files.isDirectory(entry)) {
                dirs.addAll(recursiveFileSearch(rootPath, entry, visitedRealDirs));
            }
        }

        return Stream.of(files, dirs).flatMap(List::stream).toList();
    }

    private static JsonObject writeCustomModels(List<Model> entityModels, Path modelDataPath, Path texturePathMobs, Path modelPathMobs, Path baseModelPath) throws IOException {
        Map<String, ModelGenerator.BBEntityModel> res = new LinkedHashMap<>();

        for (Model entityModel : entityModels) {
            ModelGenerator.BBEntityModel bbModel = ModelGenerator.generate(entityModel);
            var modelDir = modelDataPath.resolve(bbModel.id());
            Files.createDirectories(modelDir);

            Files.writeString(modelDir.resolve("model.animation.json"), bbModel.animations().toString(), StandardCharsets.UTF_8);
            Files.writeString(modelDir.resolve("model.geo.json"), bbModel.geo().toString(), StandardCharsets.UTF_8);

            res.put(bbModel.id(), bbModel);
        }

        ModelParser.ModelEngineFiles modelData = ModelParser.parse(res.values(), modelPathMobs);

        for (var model : modelData.models()) {
            var textureData = res.get(model.id()).textures();

            for (var entry : model.textures().entrySet()) {
                TextureGenerator.TextureData found = textureData.get(entry.getKey());
                Path resolvedPath = texturePathMobs.resolve(model.path());
                String file = model.textureFiles().get(entry.getKey());
                Files.createDirectories(resolvedPath);
                if (found != null && found.mcmeta() != null) {
                    Files.writeString(resolvedPath.resolve(file + ".png.mcmeta"), found.mcmeta().toString(), StandardCharsets.UTF_8);
                }
                Files.write(resolvedPath.resolve(file + ".png"), entry.getValue());
            }

            var modelStatePath = modelPathMobs.resolve(model.path());
            Files.createDirectories(modelStatePath);

            for (var entry : model.bones().entrySet()) {
                Files.writeString(modelStatePath.resolve(entry.getKey()), entry.getValue().toString(), StandardCharsets.UTF_8);
            }
        }

        final String itemName = ModelEngine.getModelMaterial().name().replace("minecraft:", "");
        Files.writeString(baseModelPath.resolve(itemName + ".json"), modelData.binding().toString(), StandardCharsets.UTF_8);
        return modelData.mappings();
    }

    public record Model(String data, String name, JsonObject additionalStates, Path sourceDirectory) {
        public Model(String data, String name, JsonObject additionalStates) {
            this(data, name, additionalStates, null);
        }
    }

    public record ConfigJson(String modelMappings) {
    }
}
