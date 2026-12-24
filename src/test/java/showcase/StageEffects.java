package showcase;

import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.Entity;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.metadata.display.BlockDisplayMeta;
import net.minestom.server.instance.Instance;
import net.minestom.server.instance.block.Block;
import net.minestom.server.timer.TaskSchedule;
import ca.atlasengine.multipart.GenericModel;

/** The battle's own effects, made of the same particles the creatures carry ({@link GpuParticles}), and the floor breaking up. */
final class StageEffects {
    static final String DUST_RING = "dust_ring", GEYSER = "geyser", MOTES = "motes", PUFF = "puff", WISP = "wisp", VICTORY = "victory";

    /** What a side's blows are made of: fire and gears, or souls and bones. */
    enum Element {
        FIRE("fire"), SOUL("soul");
        final String flash, glow, bits, sparks, smoke, ring;
        Element(String name) { flash = name + "_flash"; glow = name + "_glow"; bits = name + "_bits"; sparks = name + "_sparks"; smoke = name + "_smoke"; ring = name + "_ring"; }
    }

    private StageEffects() {}

    static void at(Instance instance, String effect, Point point, double scale) {
        GpuParticles.at(instance, effect, point, Math.min(point.y(), 1 + Math.max(0, Stage.height(point.x(), point.z()))), scale, null);
    }

    static void glint(Instance instance, Point point, double scale) { at(instance, "glint", point, scale); }

    /** One soldier's blow landing on another, and what it knocks off. */
    static void clash(Instance instance, boolean brass, Point point, double scale) {
        at(instance, brass ? "clash_brass" : "clash_dead", point, scale);
    }

    private static final double[] FLIGHTS = {0.2, 0.3, 0.45, 0.65, 0.9, 1.2};

    /** A shell or a soul arrow: a line of embers that crosses to its mark and bursts there. */
    static void bolt(Instance instance, Point from, Point to, boolean brass) {
        Vec path = new Vec(to.x() - from.x(), to.y() - from.y(), to.z() - from.z());
        double wanted = path.length() / 30;
        int best = 0;
        for (int i = 1; i < FLIGHTS.length; i++) if (Math.abs(FLIGHTS[i] - wanted) < Math.abs(FLIGHTS[best] - wanted)) best = i;
        // 160 pixels a second, so the size it is played at decides how far it gets.
        double scale = Math.min(4, path.length() / (10 * FLIGHTS[best]));
        GpuParticles.bolt(instance, (brass ? "shell_" : "arrow_") + best, from, scale, path, path.normalize().mul(scale / 2), (int) Math.round(FLIGHTS[best] * 20));
        later((int) Math.round(FLIGHTS[best] * 20), () -> clash(instance, brass, to, 1.8));
    }

    /** A blow landing. On the {@code ground} it also drives out a shock and dust. */
    static void impact(Instance instance, Element element, Point point, double scale, boolean ground) {
        for (String layer : new String[]{element.smoke, element.glow, element.bits, element.sparks, element.flash}) at(instance, layer, point, scale);
        if (!ground) return;
        Point floor = new Vec(point.x(), 1 + Math.max(0, Stage.height(point.x(), point.z())), point.z());
        at(instance, element.ring, floor, scale);
        at(instance, DUST_RING, floor, scale);
        Sounds.slam(instance, element == Element.FIRE, floor, scale);
    }

    static void ward(Instance instance, Point point, double scale) { at(instance, "ward", point, scale); }

    static void meet(Instance instance, Point point, double scale) { at(instance, "meet", point, scale); }

    static void cogs(Instance instance, Point point, double scale) { at(instance, "cogs", point, scale); }

    /** Cold fire standing in a ring on the floor. */
    static void runes(Instance instance, Point floor, double radius) { at(instance, "cold_ground", floor, radius * 16 / 50); }

    /** Steam let out of the floor in jets around a stamp, and cogs thrown up with it. */
    static void vents(Instance instance, Point floor, double radius) {
        for (int i = 0; i < 6; i++) {
            Point jet = floor.add(Math.cos(i * 1.047) * radius, 0.1, Math.sin(i * 1.047) * radius);
            later(i % 3 * 2, () -> at(instance, "vent", jet, 1.6));
        }
        cogs(instance, floor.add(0, 1, 0), 1.3);
    }

    /** An effect that keeps coming from a point of one of a model's bones, given in Blockbench pixels. */
    static void onBone(Instance instance, String effect, int period, GenericModel model, String bone, Vec pixels, double scale) {
        Vec local = new Vec(-pixels.x() / 4, pixels.y() / 4, pixels.z() / 4);
        GpuParticles.follow(instance, effect, period, () -> {
            Point point = model.isDestroyed() ? null : model.getBonePoint(bone, local);
            return point == null ? null : new GpuParticles.Spot(point, model.getPosition().y(), 0, scale, null, null);
        });
    }

    /** The same from a point above a model's feet. */
    static void on(Instance instance, String effect, int period, GenericModel model, Point above, double scale) {
        GpuParticles.follow(instance, effect, period, () -> model.isDestroyed() ? null
                : new GpuParticles.Spot(model.getVisualPosition(0).add(above), model.getPosition().y() - 60, 0, scale, null, null));
    }

    /**
     * The ground tearing open in a line: floor blocks within {@code width} of the path burst up in
     * turn as the front runs from one point to the other at {@code speed} blocks a tick.
     */
    static void fissure(Instance instance, Point from, Point to, double width, double speed, double height) {
        var random = new java.util.Random(Double.doubleToLongBits(from.x() * 13 + to.z()));
        double dx = to.x() - from.x(), dz = to.z() - from.z(), length = Math.hypot(dx, dz);
        double ux = dx / length, uz = dz / length;
        var byDelay = new java.util.TreeMap<Integer, java.util.List<Runnable>>();
        for (int x = (int) Math.floor(Math.min(from.x(), to.x()) - width); x <= Math.max(from.x(), to.x()) + width; x++)
            for (int z = (int) Math.floor(Math.min(from.z(), to.z()) - width); z <= Math.max(from.z(), to.z()) + width; z++) {
                double px = x + 0.5 - from.x(), pz = z + 0.5 - from.z();
                double along = px * ux + pz * uz, side = pz * ux - px * uz;
                if (along < 0 || along > length || Math.abs(side) > width) continue;
                Pos at = new Pos(x, 0, z);
                Block block = instance.getBlock(at);
                if (block.air()) continue;
                double middle = 1 - Math.abs(side) / (width + 0.5);
                double hop = height * middle * (0.6 + 0.7 * random.nextDouble());
                // Split outwards from the middle of the line, like something passing underneath.
                double lean = Math.toRadians(Math.signum(side) * (12 + 25 * random.nextDouble()));
                float[] tilt = rotation(ux, 0, uz, lean);
                byDelay.computeIfAbsent((int) Math.round(along / speed), d -> new java.util.ArrayList<>())
                        .add(() -> hop(instance, at, block, hop, tilt));
            }
        byDelay.forEach((delay, hops) -> later(delay, () -> hops.forEach(Runnable::run)));
    }

    /**
     * The floor rippling out from an impact: every floor block within {@code radius} hops up and
     * drops back as the wave front ({@code speed} blocks a tick) passes, highest near the centre.
     */
    static void ripple(Instance instance, Point centre, double radius, double speed, double height) {
        var random = new java.util.Random(Double.doubleToLongBits(centre.x() * 31 + centre.z()));
        var byDelay = new java.util.TreeMap<Integer, java.util.List<Runnable>>();
        int reach = (int) Math.ceil(radius);
        for (int dx = -reach; dx <= reach; dx++)
            for (int dz = -reach; dz <= reach; dz++) {
                int x = (int) Math.floor(centre.x()) + dx, z = (int) Math.floor(centre.z()) + dz;
                double distance = Math.hypot(x + 0.5 - centre.x(), z + 0.5 - centre.z());
                if (distance > radius) continue;
                Block block = instance.getBlock(x, 0, z);
                if (block.air()) continue;
                double fall = 1 - distance / radius;
                double hop = height * (0.25 + 0.75 * Math.sqrt(fall)) * (0.75 + 0.5 * random.nextDouble());
                // Tipped outwards, away from the impact.
                double out = Math.atan2(z + 0.5 - centre.z(), x + 0.5 - centre.x());
                float[] tilt = rotation(-Math.sin(out), 0, Math.cos(out), Math.toRadians(8 + 22 * fall * random.nextDouble()));
                byDelay.computeIfAbsent((int) Math.round(distance / speed), d -> new java.util.ArrayList<>())
                        .add(() -> hop(instance, new Pos(x, 0, z), block, hop, tilt));
            }
        byDelay.forEach((delay, hops) -> later(delay, () -> hops.forEach(Runnable::run)));
    }

    private record Hole(double x, double z, double radius) {}
    private static final java.util.List<Hole> HOLES = new java.util.ArrayList<>();

    /** The ground is open here for a while: no floor block may be thrown up inside it. */
    static void hole(Point centre, double radius, int ticks) {
        var hole = new Hole(centre.x(), centre.z(), radius + 0.8);
        HOLES.add(hole);
        later(ticks, () -> HOLES.remove(hole));
    }

    /** One floor block thrown up and dropped back into place: up in 2 ticks, down in 3. */
    private static void hop(Instance instance, Pos at, Block block, double height, float[] tilt) {
        for (Hole hole : HOLES) if (Math.hypot(at.x() + 0.5 - hole.x, at.z() + 0.5 - hole.z) < hole.radius) return;
        var display = new Entity(EntityType.BLOCK_DISPLAY);
        var meta = (BlockDisplayMeta) display.getEntityMeta();
        display.setNoGravity(true);
        meta.setBlockState(block);
        // Lit like the open floor: a display takes its light from where it stands, inside the ground.
        meta.setBrightness(0, 15);
        // A hair larger than the block it covers, so it wins against the floor while at rest.
        meta.setScale(new Vec(1.004, 1.004, 1.004));
        meta.setTranslation(new Vec(-0.002, -0.002, -0.002));
        display.setInstance(instance, at);
        later(1, () -> pose(meta, 2, new Vec(0, height, 0), tilt));
        later(3, () -> pose(meta, 3, new Vec(-0.002, -0.002, -0.002), new float[]{0, 0, 0, 1}));
        later(7, display::remove);
    }

    /** Rubble flung out of the crater, tumbling as it flies. */
    static void debris(Instance instance, Point centre, int count) {
        var random = new java.util.Random(Double.doubleToLongBits(centre.x() + centre.z() * 17));
        for (int i = 0; i < count; i++) {
            double angle = random.nextDouble() * Math.PI * 2, out = 0.25 + random.nextDouble() * 0.35;
            Vec velocity = new Vec(Math.cos(angle) * out, 0.55 + random.nextDouble() * 0.45, Math.sin(angle) * out);
            Block block = instance.getBlock((int) Math.floor(centre.x() + Math.cos(angle)), 0, (int) Math.floor(centre.z() + Math.sin(angle)));
            if (block.air()) block = Block.COBBLESTONE;
            var chunk = new Entity(EntityType.BLOCK_DISPLAY);
            var meta = (BlockDisplayMeta) chunk.getEntityMeta();
            chunk.setNoGravity(true);
            meta.setBlockState(block);
            meta.setBrightness(0, 15);
            meta.setPosRotInterpolationDuration(2);
            double size = 0.35 + random.nextDouble() * 0.35;
            meta.setScale(new Vec(size, size, size));
            chunk.setInstance(instance, new Pos(centre.x(), 1.2, centre.z()));
            double[] axis = {random.nextGaussian(), random.nextGaussian(), random.nextGaussian()};
            double spin = Math.toRadians(25 + random.nextDouble() * 30);
            var state = new Object() { Vec position = new Vec(centre.x(), 1.2, centre.z()), speed = velocity; double turned; int age; };
            MinecraftServer.getSchedulerManager().submitTask(() -> {
                if (chunk.isRemoved()) return TaskSchedule.stop();
                state.age++;
                state.speed = state.speed.add(0, -0.08, 0).mul(0.98);
                state.position = state.position.add(state.speed);
                if (state.position.y() < 1 || state.age > 60) { chunk.remove(); return TaskSchedule.stop(); }
                chunk.teleport(new Pos(state.position));
                if (state.age % 2 == 0) {
                    state.turned += spin * 2;
                    float[] turn = rotation(axis[0], axis[1], axis[2], state.turned);
                    // Turn about the chunk's middle rather than its corner.
                    Vec middle = new Vec(size / 2, size / 2, size / 2);
                    pose(meta, 2, middle.sub(rotate(turn, middle)), turn);
                }
                return TaskSchedule.tick(1);
            });
        }
    }

    private static void pose(BlockDisplayMeta meta, int ticks, Vec translation, float[] rotation) {
        meta.setTransformationInterpolationStartDelta(0);
        meta.setTransformationInterpolationDuration(ticks);
        meta.setTranslation(translation);
        meta.setLeftRotation(rotation);
    }

    /** A rotation of {@code angle} radians about an axis, as a quaternion {x, y, z, w}. */
    private static float[] rotation(double x, double y, double z, double angle) {
        double length = Math.sqrt(x * x + y * y + z * z), s = Math.sin(angle / 2) / length;
        return new float[]{(float) (x * s), (float) (y * s), (float) (z * s), (float) Math.cos(angle / 2)};
    }

    private static Vec rotate(float[] q, Vec v) {
        Vec axis = new Vec(q[0], q[1], q[2]);
        Vec t = axis.cross(v).mul(2);
        return v.add(t.mul(q[3])).add(axis.cross(t));
    }

    private static void later(int ticks, Runnable action) {
        if (ticks <= 0) action.run();
        else MinecraftServer.getSchedulerManager().scheduleTask(action, TaskSchedule.tick(ticks), TaskSchedule.stop());
    }
}
