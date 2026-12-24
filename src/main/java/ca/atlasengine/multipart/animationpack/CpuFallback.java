package ca.atlasengine.multipart.animationpack;

import ca.atlasengine.multipart.ConfigProblem;
import org.jetbrains.annotations.ApiStatus;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Tells the console, once for each cause, that a model is drawn on the CPU and where to read how to change that. */
@ApiStatus.Internal
public final class CpuFallback {
    private static final Logger LOGGER = System.getLogger(CpuFallback.class.getName());
    private static final String WIKI = "https://github.com/AtlasEngineCa/WorldSeedEntityEngine/wiki/GPU-Rendering";
    static final String BUILD = WIKI + "#build-the-pack", LIMITS = WIKI + "#instance-limits", HELP = WIKI + "#a-model-is-drawn-on-the-cpu";
    private static final Set<String> REPORTED = ConcurrentHashMap.newKeySet();

    private CpuFallback() {}

    /** No GPU pack is loaded at all, which is also how a server without GPU rendering runs. */
    public static void noPack() {
        if (REPORTED.add("")) LOGGER.log(Level.INFO, "No GPU pack is loaded, so models are drawn on the CPU, with one entity for each "
                + "moving part. How to build a GPU pack: " + BUILD);
    }

    static void model(String id, String reason, String help) {
        // A scale in the reason would make every copy a new cause.
        if (!REPORTED.add(id + reason.split("[0-9:]", 2)[0])) return;
        String message = "Model '" + id + "' falls back to CPU rendering: " + reason + ". See " + help;
        // A full pack is how a busy server runs; everything else has to be put right.
        if (help.equals(LIMITS)) LOGGER.log(Level.WARNING, message); else LOGGER.log(Level.ERROR, ConfigProblem.red(message));
    }
}
