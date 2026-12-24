package showcase;

import com.google.gson.JsonParser;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.instance.Instance;
import net.minestom.server.MinecraftServer;
import net.minestom.server.timer.TaskSchedule;
import ca.atlasengine.multipart.GenericModel;
import ca.atlasengine.multipart.ModelEngine;
import ca.atlasengine.multipart.animations.AnimationEffect;
import ca.atlasengine.multipart.animations.AnimationHandler;
import net.worldseed.particleemitter.runtime.EffectAnchor;
import net.worldseed.particleemitter.runtime.EffectHandle;
import net.worldseed.particleemitter.runtime.ParticleEffects;
import net.worldseed.particleemitter.runtime.PlayOptions;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Supplier;

/** The battle's effects, played by ParticleEmitter. */
final class GpuParticles {
    /** Where a burst starts, and what it starts from. */
    record Spot(Point point, double floor, double yaw, double scale, @Nullable Vec heading, @Nullable Point axis) {}

    private GpuParticles() {}

    /** The effects with fire or light in them, and how far from their middle it stands, in blocks. */
    private static final java.util.Map<String, Double> FIRES = new java.util.HashMap<>();
    /** Somebody who walks about in the fighting, by their world: where they stand. Fire right before their eyes would hide everything. */
    static final java.util.Map<Instance, Pos> WALKERS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Set<String> BURNS = java.util.Set.of("soul", "gloom", "flash", "ember");
    private static final double FROM_EYES = 3;

    private static boolean blinds(@Nullable Instance instance, @Nullable String effect, Point point, double scale, @Nullable Vec path) {
        Pos eyes = instance == null ? null : WALKERS.get(instance);
        Double reach = eyes == null || effect == null ? null : FIRES.get(effect.substring(effect.indexOf(':') + 1));
        if (reach == null || Math.abs(point.y() - eyes.y()) > 8) return false;
        double x = eyes.x() - point.x(), z = eyes.z() - point.z();
        if (path != null) {   // one that flies: as close as it will come
            double along = Math.clamp((x * path.x() + z * path.z()) / Math.max(0.01, path.x() * path.x() + path.z() * path.z()), 0, 1);
            x -= path.x() * along; z -= path.z() * along;
        }
        return Math.abs(Math.hypot(x, z) - reach * scale) < FROM_EYES;
    }

    /** A shell or an arrow on its way: how it moves in a tick, how many ticks it flies, and how many it has flown. */
    private static final class Bolt {
        final EffectHandle handle; final Point from; final Vec step; final int ticks; int age;
        Bolt(EffectHandle handle, Point from, Vec step, int ticks) { this.handle = handle; this.from = from; this.step = step; this.ticks = ticks; }
        double far(double at, Point eyes) { return from.add(step.mul(Math.clamp(at, 0, ticks))).distance(eyes); }
    }
    private static final java.util.Map<Instance, java.util.List<Bolt>> BOLTS = new java.util.concurrent.ConcurrentHashMap<>();
    /** The line of embers is this long, in ticks; so far ahead is looked, in ticks, as a client is late; and so close, in blocks, would fill the picture. */
    private static final int TAIL = 3, AHEAD = 8;
    static final double HIDES = 3.5;
    /** Where they walk who walks about in this world, every tick. What was far from them when it was shot, and is right before their eyes if they walk on, is taken out of the air. */
    static void walks(Instance world, Pos at) {
        Pos last = WALKERS.put(world, at);
        var bolts = BOLTS.get(world);
        if (bolts == null) return;
        Vec step = last == null || last.distance(at) > 1 ? Vec.ZERO : at.sub(last).asVec();
        bolts.removeIf(bolt -> {
            for (double k = 0; k <= AHEAD; k += 0.5) {
                Point eyes = at.add(step.mul(k)).add(0, Stage.EYES, 0);
                for (int tail = 0; tail <= TAIL; tail++) if (bolt.far(bolt.age + k - tail, eyes) < HIDES) {
                    bolt.handle.stop();
                    return true;
                }
            }
            return ++bolt.age > bolt.ticks + TAIL;
        });
    }
    static void stands(Instance world) { WALKERS.remove(world); BOLTS.remove(world); }

    /** One that flies {@code path}, this much of it in a tick, for so many ticks. */
    static void bolt(Instance instance, String name, Point from, double scale, Vec path, Vec step, int ticks) {
        EffectHandle handle = play(instance, name, new Spot(from, from.y(), 0, scale, path, null));
        if (handle != null && WALKERS.containsKey(instance)) BOLTS.computeIfAbsent(instance, _ -> new java.util.concurrent.CopyOnWriteArrayList<>()).add(new Bolt(handle, from, step, ticks));
    }

    /** False until {@link #load}: without a GPU pack there are no effects. */
    private static boolean loaded;
    /** Finds out which of the effects in this folder could blind somebody. */
    static void load(Path folder) throws IOException {
        loaded = true;
        try (var files = Files.list(folder)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".particle.json")).toList()) {
                double reach = -1;
                for (var each : JsonParser.parseString(Files.readString(file)).getAsJsonObject().getAsJsonObject("particle_effect").getAsJsonObject("description").getAsJsonObject("minestom").getAsJsonObject("gpu").getAsJsonArray("layers")) {
                    var layer = each.getAsJsonObject();
                    if (!layer.has("preset") || !BURNS.contains(layer.get("preset").getAsString())) continue;
                    reach = Math.max(reach, layer.has("radius") ? layer.get("radius").getAsDouble() / 16 : 0);
                }
                if (reach >= 0) FIRES.put(file.getFileName().toString().replace(".particle.json", ""), reach);
            }
        }
    }

    /** The effects a creature's clips carry. */
    static void onEffect(GenericModel model, AnimationEffect effect) {
        Sounds.clip(model, effect);
        if (!loaded) return;
        if (effect.effect() != null && WALKERS.containsKey(model.getInstance())) {
            Point from = effect.locator() == null ? null : model.getLocator(effect.locator());
            if (blinds(model.getInstance(), effect.effect(), from == null ? model.getPosition() : from, model.getGlobalScale(), null)) return;
        }
        AnimationHandler.DEFAULT_EFFECT_HANDLER.onEffect(model, effect);
    }

    static void at(Instance instance, String name, Point point, double floor, double scale, @Nullable Vec heading) {
        play(instance, name, new Spot(point, floor, 0, scale, heading, null));
    }

    /** An effect that is taken away all at once after some ticks. */
    static void until(Instance instance, String name, Point floor, double scale, int ticks) {
        EffectHandle handle = play(instance, name, new Spot(floor, floor.y(), 0, scale, null, null));
        if (handle != null) Stage.later(ticks, handle::stop);
    }

    static void follow(Instance instance, String name, int period, Supplier<@Nullable Spot> spot) {
        MinecraftServer.getSchedulerManager().scheduleTask(() -> {
            Spot from = spot.get();
            if (from != null && from.point.y() > -5) play(instance, name, from);   // nothing from under the floor
        }, TaskSchedule.tick(period), TaskSchedule.tick(period));
    }

    private static @Nullable EffectHandle play(Instance instance, String name, Spot spot) {
        Sounds.effect(instance, name, spot.point);
        if (!loaded || blinds(instance, name, spot.point, spot.scale, spot.heading)) return null;
        double yaw = spot.heading == null ? spot.yaw : Math.toDegrees(Math.atan2(-spot.heading.x(), spot.heading.z()));
        return ((ParticleEffects) ModelEngine.getParticleEffects()).play(name, new EffectAnchor() {
            @Override public Instance instance() { return instance; }
            @Override public Point position() { return spot.point; }
            @Override public Point floor() { return new Vec(spot.point.x(), spot.floor, spot.point.z()); }
            @Override public @Nullable Point locator(String target) { return spot.heading == null ? null : spot.point.add(spot.heading); }
        }, PlayOptions.create().yaw(yaw).scale(spot.scale));
    }
}
