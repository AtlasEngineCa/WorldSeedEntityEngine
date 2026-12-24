package showcase;

import ca.atlasengine.multipart.ModelEngine;
import ca.atlasengine.multipart.pack.ResourcePackBundle;
import ca.atlasengine.resourcepack.PackBuilder;
import org.apache.commons.io.FileUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** The benchmark's resource pack. Every model is in it twice: compiled into the shaders (tier 1), and as {@link #MAP} in its maps (tier 2). */
public final class BenchmarkPack {
    public static final String MAP = "map_";
    private static final Path RESOURCES = Path.of("src/test/resources"), ASSETS = Path.of("build/benchmark-assets"), OUT = Path.of("build/benchmark-pack");

    private BenchmarkPack() {}

    /** Builds the pack with room for {@code copies} of each model, and loads it. */
    public static ResourcePackBundle load(List<String> models, int copies) throws IOException, InterruptedException {
        FileUtils.deleteDirectory(ASSETS.toFile());
        Path sources = Files.createDirectories(ASSETS.resolve("sources")), pack = ASSETS.resolve("resourcepack");
        FileUtils.copyDirectory(RESOURCES.resolve("resourcepack_template").toFile(), pack.toFile());
        String python = PackTools.python();
        PackTools.shaders(python);
        var command = new ArrayList<>(List.of(python, "tools/build_gpu_pack.py", "--assets", ASSETS.toString(), "--out", OUT.toString(), "--channels", "" + copies));
        for (String model : models) {
            for (String copy : List.of(model, MAP + model)) {
                Files.copy(RESOURCES.resolve("bbmodel").resolve(model), sources.resolve(copy));
                command.addAll(List.of("--model", copy));
            }
            command.addAll(List.of("--shader-model", model));
        }
        Files.writeString(ASSETS.resolve("model_mappings.json"), PackBuilder.generate(sources, pack, ASSETS.resolve("models")).modelMappings());
        PackTools.run(command);
        ModelEngine.loadPack(OUT);
        return ResourcePackBundle.fromDirectory(OUT);
    }
}
