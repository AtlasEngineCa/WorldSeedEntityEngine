package showcase;

import net.kyori.adventure.key.Key;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.instance.block.Block;
import net.minestom.server.item.Material;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Which of the city's little stories a player has collected: those they have watched to the end. Kept by UUID, in a file with
 * a line for each step. {@link Life} says where a story is, and {@link Film} shows it.
 */
final class Anecdotes {
    private static final Logger LOG = LoggerFactory.getLogger(Anecdotes.class);

    /** All of them: the title and the icon. */
    enum Tale {
        SMITH("Asleep at the Anvil", Material.ANVIL),
        STALL("Persistence Bears Fruit", Material.GOLDEN_APPLE),
        CARTER("Hat Trick", Material.LEATHER_HELMET),
        NEIGHBOUR("The Big Neighbor", Material.DARK_OAK_DOOR),
        ORGAN("An Audience of One", Material.NOTE_BLOCK),
        LAMPLIGHTER("Night Owl", Material.LANTERN),
        POTATO("Hot Potato", Material.BAKED_POTATO),
        WATER("Gone Fishing", Material.COD),
        GLASS("Handle with Care", Material.GLASS_PANE),
        SKITTLES("Strike!", Material.HEART_OF_THE_SEA),
        FETCH("Who Fetches Whom", Material.BONE),
        TOLL("Small Change", Material.GOLD_NUGGET),
        GHOST("Boo!", Material.PHANTOM_MEMBRANE),
        GUARDS("Not a Muscle", Material.IRON_SWORD),
        SWEEPER("Swept Away", Material.BRUSH),
        RACE("The Long Way Round", Material.COMPASS);

        final String title;
        final Material icon;
        Tale(String title, Material icon) { this.title = title; this.icon = icon; }
    }

    /** One of them in the city: where the feet of those it is about are now. */
    record Scene(Tale tale, Supplier<List<Pos>> where) {}
    interface Walls { boolean at(double x, double y, double z); }
    /** The sounds of the two steps, in {@code assets/wsee/sounds.json}. */
    static final Key NEAR = Key.key("wsee", "chime.found"), COLLECTED = Key.key("wsee", "chime.collected");
    /** How near somebody has to come, in blocks. */
    static final double RADIUS = 18;
    /** A sound that begins closer than this has no clear direction. */
    static final double CLOSEST = 2;
    /** The places on a creature that are looked at, by their height and how far aside they are, and the step along the line of sight. */
    private static final double[] BODY = {0.4, 0.9, 1.5}, ASIDE = {0, -0.35, 0.35};
    private static final double STEP = 0.15;
    /** So many of the nine have to be in sight for a story to be found. */
    static final int CLEAR = 6;

    private final List<Scene> scenes;
    private final Walls walls;
    private final Map<UUID, Set<Tale>> collected = new HashMap<>();
    /** Those whose own story has come to its end. */
    private final Set<UUID> heroes = new HashSet<>();

    /** The file: a UUID and the name of a story a line, or {@link #HERO}. Null keeps nothing. */
    private final @Nullable Path file;
    private static final String HERO = "DEFENDED";

    Anecdotes(List<Scene> scenes, Walls walls) { this(scenes, walls, null); }
    Anecdotes(List<Scene> scenes, Walls walls, @Nullable Path file) {
        this.scenes = scenes; this.walls = walls; this.file = file;
        if (file == null || !Files.isRegularFile(file)) return;
        try (var lines = Files.lines(file)) { lines.forEach(this::read); }
        catch (IOException | UncheckedIOException e) { LOG.warn("Cannot read {}", file, e); }
    }
    /** A line that was cut off, or names a story that is gone, counts for nothing. */
    private void read(String line) {
        String[] words = line.split(" ");
        if (words.length != 2) return;
        try {
            UUID who = UUID.fromString(words[0]);
            if (words[1].equals(HERO)) heroes.add(who);
            else collected.computeIfAbsent(who, _ -> EnumSet.noneOf(Tale.class)).add(Tale.valueOf(words[1]));
        } catch (IllegalArgumentException _) {}
    }
    private void keep(UUID who, String what) {
        if (file == null) return;
        try {
            if (file.getParent() != null) Files.createDirectories(file.getParent());
            Files.writeString(file, who + " " + what + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) { LOG.warn("Cannot write {}", file, e); }
    }

    void defended(UUID who) { if (heroes.add(who)) keep(who, HERO); }
    boolean hero(UUID who) { return heroes.contains(who); }
    int all() { return scenes.size(); }
    int collected(UUID who) { return collected.getOrDefault(who, Set.of()).size(); }

    boolean has(UUID who, Tale tale) { return collected.getOrDefault(who, Set.of()).contains(tale); }
    /** They have seen it to its end. */
    void collect(UUID who, Tale tale) { if (collected.computeIfAbsent(who, _ -> EnumSet.noneOf(Tale.class)).add(tale)) keep(who, tale.name()); }

    /** The nearest one that somebody whose feet are here can see and has not collected. Null if there is none. */
    @Nullable Tale find(UUID who, Pos at) {
        Tale found = null;
        double best = RADIUS;
        for (Scene scene : scenes) {
            if (has(who, scene.tale)) continue;
            for (Pos one : scene.where.get()) {
                double far = one.distance(at);
                if (far <= best && sees(at, one)) { best = far; found = scene.tale; }
            }
        }
        return found;
    }

    /** Where a story sounds from now, for somebody here: from the nearest of those it is about. */
    Pos from(Tale tale, Pos at) {
        return scenes.stream().filter(scene -> scene.tale == tale).flatMap(scene -> scene.where.get().stream())
                .min(Comparator.comparingDouble(one -> flat(one, at))).map(one -> source(at, one)).orElse(at);
    }
    private static double flat(Point a, Point b) { return Math.hypot(a.x() - b.x(), a.z() - b.z()); }

    /** At the height of somebody's ears where this creature stands, and at least {@link #CLOSEST} away from a player whose feet are here. */
    static Pos source(Pos at, Pos one) {
        double dx = one.x() - at.x(), dz = one.z() - at.z(), far = Math.hypot(dx, dz), y = one.y() + Stage.EYES;
        if (far >= CLOSEST) return new Pos(one.x(), y, one.z());
        if (far < 0.01) { double yaw = Math.toRadians(at.yaw()); dx = -Math.sin(yaw); dz = Math.cos(yaw); far = 1; }
        return new Pos(at.x() + dx / far * CLOSEST, y, at.z() + dz / far * CLOSEST);
    }

    /** From somebody's eyes to so many places on a creature, both given by their feet. */
    private boolean sees(Pos at, Pos one) {
        int clear = CLEAR;
        double far = Math.max(0.01, flat(at, one)), acrossX = (one.z() - at.z()) / far, acrossZ = (at.x() - one.x()) / far;
        int left = BODY.length * ASIDE.length;
        for (double aside : ASIDE)
            for (double high : BODY) {
                if (clear(at.x(), at.y() + Stage.EYES, at.z(), one.x() + acrossX * aside, one.y() + high, one.z() + acrossZ * aside) && --clear == 0) return true;
                if (--left < clear) return false;
            }
        return false;
    }
    private boolean clear(double x, double y, double z, double toX, double toY, double toZ) {
        double dx = toX - x, dy = toY - y, dz = toZ - z;
        int steps = (int) Math.ceil(Math.sqrt(dx * dx + dy * dy + dz * dz) / STEP);
        for (int i = 1; i < steps; i++) {
            double t = i / (double) steps;
            if (walls.at(x + dx * t, y + dy * t, z + dz * t)) return false;
        }
        return true;
    }

    /** The props that nobody can look through: the middle, the height of the feet, how wide, how high. */
    private static final List<double[]> CLOSED = City.props().stream().map(prop -> switch (prop.model()) {
        case "kiosk" -> new double[]{prop.x(), prop.y(), prop.z(), 1.9, 5};
        case "stall" -> new double[]{prop.x(), prop.y(), prop.z(), 1.2, 3.8};
        case "pump" -> new double[]{prop.x(), prop.y(), prop.z(), 0.9, 6};
        default -> null;
    }).filter(java.util.Objects::nonNull).toList();

    /** Whatever of the city hides what is behind it: its blocks in their own shape, so that one can look past a post. Glass hides nothing. */
    static boolean wall(double x, double y, double z) {
        for (double[] one : CLOSED) if (y >= one[1] - 1 && y < one[1] + one[4] && Math.hypot(x - one[0], z - one[2]) < one[3]) return true;
        int blockX = (int) Math.floor(x), blockY = (int) Math.floor(y), blockZ = (int) Math.floor(z);
        Block block = City.at(blockX, blockY, blockZ);
        if (block == null || !block.solid() || block.name().contains("glass")) return false;
        var shape = block.registry().collisionShape();
        var low = shape.relativeStart(); var high = shape.relativeEnd();
        return x - blockX >= low.x() && x - blockX <= high.x() && y - blockY >= low.y() && y - blockY <= high.y() && z - blockZ >= low.z() && z - blockZ <= high.z();
    }
}
