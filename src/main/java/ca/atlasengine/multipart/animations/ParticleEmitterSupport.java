package ca.atlasengine.multipart.animations;

import ca.atlasengine.multipart.GenericModel;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Classpath-safe facade for optional {@code ParticleEmitter} auto-integration.
 * <p>
 * This class intentionally has NO compile-time references to {@code net.worldseed.particleemitter.*}.
 * If {@code ParticleEmitter} is not present on the runtime classpath, {@link #isAvailable()} returns
 * {@code false} and WSEE falls back seamlessly to vanilla Minecraft particles with zero hard dependency.
 */
@ApiStatus.Internal
public final class ParticleEmitterSupport {
    private static final boolean PRESENT = detect();
    private static volatile boolean enabled = true;
    private static volatile @Nullable Bridge bridge;

    interface Bridge {
        int loadDirectory(Path directory) throws IOException;

        boolean tryPlay(GenericModel model, AnimationEffect effect);

        void setRuntime(@Nullable Object runtime);

        @Nullable Object getRuntime();

        void reset();
    }

    private ParticleEmitterSupport() {
    }

    private static boolean detect() {
        try {
            Class.forName("net.worldseed.particleemitter.runtime.ParticleEffects", false,
                    ParticleEmitterSupport.class.getClassLoader());
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** True if {@code ParticleEmitter} is present on the classpath and enabled. */
    public static boolean isAvailable() {
        return PRESENT && enabled;
    }

    /** Internal test hook to simulate absence of {@code ParticleEmitter} on the classpath. */
    static void setEnabledForTesting(boolean value) {
        enabled = value;
    }

    private static @Nullable Bridge bridge() {
        if (!isAvailable()) return null;
        Bridge b = bridge;
        if (b != null) return b;
        synchronized (ParticleEmitterSupport.class) {
            if (bridge == null) {
                try {
                    bridge = (Bridge) Class.forName("ca.atlasengine.multipart.animations.ParticleEmitterBridge")
                            .getDeclaredConstructor().newInstance();
                } catch (Throwable other) {
                    ca.atlasengine.multipart.ConfigProblem.report("This version of ParticleEmitter does not work with WSEE, so particle effects are not shown: " + other);
                    enabled = false;
                    return null;
                }
            }
            return bridge;
        }
    }

    /** Loads all {@code *.particle.json} files (and optional {@code particle_atlas.json}) from {@code directory}. */
    public static int loadDirectory(Path directory) throws IOException {
        Bridge b = bridge();
        if (b != null) return b.loadDirectory(directory);
        if (!PRESENT) try (var files = java.nio.file.Files.walk(directory)) {
            long effects = files.filter(file -> file.toString().endsWith(".particle.json")).count();
            if (effects > 0) ca.atlasengine.multipart.ConfigProblem.report("ParticleEmitter is not installed, so the " + effects + " particle effects in "
                    + directory.toAbsolutePath() + " are not shown. Add net.worldseed.particleemitter:ParticleEmitter to the server.");
        }
        return 0;
    }

    /** Attempts to play {@code effect} via {@code ParticleEmitter}. Returns {@code false} if unavailable or not registered. */
    public static boolean tryPlay(GenericModel model, AnimationEffect effect) {
        Bridge b = bridge();
        return b != null && b.tryPlay(model, effect);
    }

    /** Supplies an existing {@code ParticleEffects} instance for WSEE to share, or {@code null} to revert to default. */
    public static void setRuntime(@Nullable Object particleEffects) {
        Bridge b = bridge();
        if (b != null) b.setRuntime(particleEffects);
    }

    public static @Nullable Object getRuntime() {
        Bridge b = bridge();
        return b == null ? null : b.getRuntime();
    }

    public static void reset() {
        Bridge b = bridge;
        if (b != null) b.reset();
    }
}
