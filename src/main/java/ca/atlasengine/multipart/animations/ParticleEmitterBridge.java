package ca.atlasengine.multipart.animations;

import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Point;
import net.minestom.server.instance.Instance;
import ca.atlasengine.multipart.GenericModel;
import ca.atlasengine.multipart.ModelEngine;
import ca.atlasengine.multipart.GenericModelImpl;
import net.worldseed.particleemitter.effect.ParticleEffect;
import net.worldseed.particleemitter.molang.MolangContext;
import net.worldseed.particleemitter.molang.MolangExpression;
import net.worldseed.particleemitter.molang.MolangParser;
import net.worldseed.particleemitter.molang.MolangVariables;
import net.worldseed.particleemitter.render.GpuParticleAtlas;
import net.worldseed.particleemitter.render.ParticleFontAtlas;
import net.worldseed.particleemitter.runtime.EffectAnchor;
import net.worldseed.particleemitter.runtime.EffectHandle;
import net.worldseed.particleemitter.runtime.ParticleEffects;
import net.worldseed.particleemitter.runtime.PlayOptions;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Isolated optional bridge to {@code ParticleEmitter}. Loaded ONLY by {@link ParticleEmitterSupport}
 * when {@code ParticleEmitter} is detected on the runtime classpath.
 */
final class ParticleEmitterBridge implements ParticleEmitterSupport.Bridge {
    private volatile @Nullable ParticleEffects customRuntime;
    private volatile @Nullable ParticleEffects ownedRuntime;

    ParticleEmitterBridge() {
    }

    private ParticleEffects runtime() {
        ParticleEffects custom = customRuntime;
        if (custom != null) return custom;
        ParticleEffects owned = ownedRuntime;
        if (owned != null) return owned;
        synchronized (this) {
            if (ownedRuntime == null) {
                var scheduler = MinecraftServer.process() != null ? MinecraftServer.getSchedulerManager() : null;
                ParticleEffects created = new ParticleEffects(scheduler);
                // Players in CPU mode have no shader that could draw them.
                created.setGpuViewers(player -> ModelEngine.getPlayerSettings(player).gpuEnabled());
                ownedRuntime = created;
            }
            return ownedRuntime;
        }
    }

    @Override
    public void setRuntime(@Nullable Object runtime) {
        if (runtime != null && !(runtime instanceof ParticleEffects)) {
            throw new IllegalArgumentException("Expected a ParticleEffects instance, got " + runtime.getClass().getName());
        }
        this.customRuntime = (ParticleEffects) runtime;
    }

    @Override
    public @Nullable Object getRuntime() {
        return runtime();
    }

    @Override
    public int loadDirectory(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) return 0;
        ParticleEffects fx = runtime();
        int count = 0;
        List<Path> jsonFiles;
        try (Stream<Path> walk = Files.walk(directory)) {
            jsonFiles = walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".json"))
                    .sorted()
                    .toList();
        }
        for (Path file : jsonFiles) {
            String name = file.getFileName().toString();
            if (name.equals("particle_atlas.json")) {
                fx.setFontAtlas(ParticleFontAtlas.loadManifest(file));
                continue;
            }
            if (name.equals("gpu_atlas.json")) {
                fx.setGpuAtlas(GpuParticleAtlas.loadManifest(file));
                continue;
            }
            if (!name.endsWith(".particle.json") && !directory.equals(file.getParent())) continue;
            String id = stem(name);
            ParticleEffect parsed = ParticleEffect.load(file);
            fx.register(id, parsed);
            fx.register(parsed);
            count++;
        }
        return count;
    }

    @Override
    public boolean tryPlay(GenericModel model, AnimationEffect animEffect) {
        ParticleEffects fx = runtime();
        ParticleEffect resolved = resolveEffect(fx, animEffect);
        if (resolved == null) return false;

        Instance instance = model.getInstance();
        if (instance == null || model.isDestroyed()) return true;

        String locator = animEffect.locator();
        // TextDisplay custom particles interpolate over 1 client tick (50 ms), so subtract 1 tick
        // from the GPU lookahead playback lag to stay phase-locked with the rendered GPU mesh.
        final int clientInterpTicks = 1;
        EffectAnchor anchor = new EffectAnchor() {
            @Override
            public @Nullable Instance instance() {
                return model.isDestroyed() ? null : model.getInstance();
            }

            @Override
            public @Nullable Point position() {
                if (model.isDestroyed() || model.getInstance() == null) return null;
                if (locator != null && !locator.isBlank()) {
                    try {
                        Point p = model.getVisualLocator(locator, clientInterpTicks);
                        if (p != null) return p;
                    } catch (Exception ignored) {
                    }
                }
                return model.getVisualPosition(clientInterpTicks);
            }

            @Override
            public Point floor() {
                return model.getVisualPosition(clientInterpTicks);
            }

            @Override
            public @Nullable Point locator(String name) {
                return model.getVisualLocator(name, clientInterpTicks);
            }

            @Override
            public double yaw() {
                return model.getVisualGlobalRotation(clientInterpTicks);
            }

            @Override
            public double pitch() {
                return model.getVisualPitch(clientInterpTicks);
            }
        };

        PlayOptions options = PlayOptions.create()
                .yaw(model.getVisualGlobalRotation(clientInterpTicks))
                .pitch(model.getVisualPitch(clientInterpTicks))
                // Effects are authored for the model at its own size.
                .scale(model.getGlobalScale())
                // The graphics card shows a burst at once, not a tick later like a gliding display.
                .gpuDelay(model.getVisualLagTicks() > 0 ? clientInterpTicks : 0)
                .viewerFilter(model::isViewer);

        applyPreEffectScript(animEffect.script(), options);

        EffectHandle handle = fx.play(resolved, anchor, options);
        if (model instanceof GenericModelImpl impl) {
            Runnable stop = handle::stop;
            impl.addDestroyHook(stop);
            // Otherwise a model that lives for hours keeps every effect it ever played.
            handle.onComplete(() -> impl.removeDestroyHook(stop));
        }
        return true;
    }

    private static @Nullable ParticleEffect resolveEffect(ParticleEffects fx, AnimationEffect animEffect) {
        if (animEffect.effect() != null && !animEffect.effect().isBlank()) {
            ParticleEffect found = fx.get(animEffect.effect().trim());
            if (found != null) return found;
        }
        if (animEffect.file() != null && !animEffect.file().isBlank()) {
            String f = animEffect.file().replace('\\', '/').trim();
            int slash = f.lastIndexOf('/');
            String base = slash >= 0 ? f.substring(slash + 1) : f;
            ParticleEffect found = fx.get(stem(base));
            if (found != null) return found;
        }
        return null;
    }

    private static void applyPreEffectScript(@Nullable String script, PlayOptions options) {
        if (script == null || script.isBlank()) return;
        try {
            MolangVariables vars = new MolangVariables();
            MolangExpression expr = MolangParser.parse(script, vars);
            MolangContext ctx = new MolangContext(vars);
            expr.evaluate(ctx);
            for (Map.Entry<String, Integer> entry : vars.names().entrySet()) {
                String name = entry.getKey();
                if (!MolangVariables.isBuiltIn(name) && ctx.isSet(entry.getValue())) {
                    options.variable(name, ctx.get(entry.getValue()));
                }
            }
        } catch (RuntimeException ignored) {
            // Invalid pre-effect script should not prevent the particle effect from spawning.
        }
    }

    private static String stem(String fileName) {
        if (fileName.endsWith(".particle.json")) return fileName.substring(0, fileName.length() - 14);
        if (fileName.endsWith(".json")) return fileName.substring(0, fileName.length() - 5);
        return fileName;
    }

    @Override
    public void reset() {
        ParticleEffects owned = ownedRuntime;
        ownedRuntime = null;
        customRuntime = null;
        if (owned != null) owned.close();
    }
}
