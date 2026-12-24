package ca.atlasengine.multipart.performance;

import com.google.gson.JsonParser;
import ca.atlasengine.resourcepack.PackBuilder;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The GPU packs these tests play from, so that they do not depend on what the demo shows. They are
 * built into {@code build/} on first use and again when a model, a tool or a rig changes. Tests are
 * skipped without Python and its packages or the extracted vanilla shaders.
 */
public final class TestPack {
    private static final Path MODELS=Path.of("src/test/resources/bbmodel"),TOOLS=Path.of("tools");
    public static final String GOLEM="gem_golem.bbmodel";
    /** The small common model, in a folder: a model ID may be a path. */
    public static final String TICKTICK="clockwork/ticktick.bbmodel";
    static final String HOUND="marrowhound.bbmodel",OWL="hootvalve.bbmodel";
    /** The models of the demo. */
    public static final List<String> CREATURES=List.of("boilermaw","tinguard","ticktick","brassclaw","bombard","hootvalve",
            "gravewarden","boneguard","marrowhound","tollkeeper","palebow","shroud");
    /** CrowdStartTest has 150 golems. */
    private static final int CHANNELS=160;
    private static final Map<String,Path> READY=new HashMap<>();
    private TestPack() {}

    /** Mesh and texture compiled into the shaders, two instances to a map, expressions evaluated by the client. */
    public static Path inline() throws Exception {
        return pack("inline",List.of(GOLEM,TICKTICK,SyntheticRigs.LARGE,SyntheticRigs.WALKER));
    }
    /** Mesh and texture in the maps, a large model split over several of them: what a pack of many models is. */
    public static Path mapResident() throws Exception {
        var models=new ArrayList<>(List.of(SyntheticRigs.LARGE,SyntheticRigs.BUSY_SMALL,SyntheticRigs.BUSY_MEDIUM,SyntheticRigs.BUSY_BIG));for(String creature:CREATURES)models.add(creature+".bbmodel");
        return pack("map-resident",models);
    }

    /** The clips of a model in the repository, and whether each of them loops. */
    static Map<String,Boolean> clips(String creature) throws IOException {
        var clips=new LinkedHashMap<String,Boolean>();
        for(var clip:JsonParser.parseString(Files.readString(MODELS.resolve(creature+".bbmodel"))).getAsJsonObject().getAsJsonArray("animations"))
            clips.put(clip.getAsJsonObject().get("name").getAsString(),clip.getAsJsonObject().get("loop").getAsString().equals("loop"));
        return clips;
    }
    private static synchronized Path pack(String mode,List<String> models) throws Exception {
        var ready=READY.get(mode);if(ready!=null)return ready;
        assumeTrue(Files.isDirectory(TOOLS.resolve("vanilla-26.4/assets")),"The vanilla shaders are not extracted");
        assumeTrue(succeeds("python3","-c","import numpy, scipy, PIL"),"Python 3 with numpy, scipy and pillow is missing");
        Path out=Path.of("build/test-gpu-pack-"+mode),stamp=out.resolveSibling(out.getFileName()+".stamp");
        Files.createDirectories(out.toAbsolutePath().getParent());
        String inputs=inputs(models);
        // Several test JVMs come here at once: one builds, the others wait for it.
        try(var channel=FileChannel.open(out.resolveSibling(out.getFileName()+".lock"),StandardOpenOption.CREATE,StandardOpenOption.WRITE);
            var lock=channel.lock()) {
            if(!Files.exists(out.resolve("render-pack.json")) || !Files.exists(stamp) || !Files.readString(stamp).equals(inputs)) {
                Files.deleteIfExists(stamp);build(mode,models,out);Files.writeString(stamp,inputs);
            }
        }
        READY.put(mode,out);return out;
    }
    private static void build(String mode,List<String> models,Path out) throws Exception {
        Path stage=Files.createTempDirectory("wsee-test-pack");
        try {
            for(String model:models){Path file=stage.resolve("bbmodel").resolve(model);Files.createDirectories(file.getParent());Files.writeString(file,source(model));}
            Path assets=stage.resolve("assets");
            var config=PackBuilder.generate(stage.resolve("bbmodel"),assets.resolve("resourcepack"),assets.resolve("models"));
            Files.writeString(assets.resolve("model_mappings.json"),config.modelMappings());
            var command=new ArrayList<>(List.of("python3",TOOLS.resolve("build_gpu_pack.py").toString(),"--assets",assets.toString(),
                    "--out",out.toString(),"--channels",String.valueOf(CHANNELS),"--mode",mode,"--shader-target","default"));
            for(String model:models){command.add("--model");command.add(model);}
            Path log=stage.resolve("log");
            if(new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start().waitFor()!=0)
                throw new AssertionError("The "+mode+" test pack could not be built:\n"+Files.readString(log));
        } finally {
            try(var files=Files.walk(stage)){for(Path file:files.sorted(Comparator.reverseOrder()).toList())Files.delete(file);}
        }
    }
    private static String source(String model) throws IOException {
        return switch(model) {
            case SyntheticRigs.LARGE -> SyntheticRigs.largeFlyer();
            case SyntheticRigs.WALKER -> SyntheticRigs.proceduralWalker();
            case SyntheticRigs.BUSY_SMALL -> SyntheticRigs.busy(28);
            case SyntheticRigs.BUSY_MEDIUM -> SyntheticRigs.busy(48);
            case SyntheticRigs.BUSY_BIG -> SyntheticRigs.busy(85);
            default -> Files.readString(MODELS.resolve(Path.of(model).getFileName()));
        };
    }
    private static String inputs(List<String> models) throws Exception {
        var digest=MessageDigest.getInstance("SHA-256");digest.update((models+" "+CHANNELS).getBytes());
        for(String model:models)digest.update(source(model).getBytes());
        for(Path directory:List.of(TOOLS,Path.of("src/main/java/ca/atlasengine/resourcepack")))
            try(Stream<Path> files=Files.walk(directory)) {
                for(Path file:files.filter(Files::isRegularFile).filter(file->file.toString().matches(".*\\.(py|json|java|vsh|fsh|glsl)")).sorted().toList()) {
                    digest.update(file.toString().getBytes());digest.update(Files.readAllBytes(file));
                }
            }
        return HexFormat.of().formatHex(digest.digest());
    }
    private static boolean succeeds(String... command) throws InterruptedException {
        try {
            return new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor()==0;
        } catch(IOException missing){return false;}
    }
}
