package showcase;

import net.minestom.server.coordinate.Pos;
import net.minestom.server.instance.block.Block;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Where players may be: whatever can be walked to from the long bridge, that is the streets, the stairs, the squares, the
 * bridges and the quay. Water, roofs, ledges, closed courtyards and the mountains are off the path.
 */
final class Ground {
    /** The block somebody's feet are in. */
    private record Spot(int x, int y, int z) {}
    /** The bridges run straight out from the island, and end here, at the foot of the mountains. */
    private static final double SHORE = 160, ISLAND = 113, BRIDGE = 6;
    private static final Set<Spot> PATH = new HashSet<>();
    /** Those of them with room all round, where somebody can be put. */
    private static final Set<Spot> FREE = new HashSet<>();
    /** Where there is path at any height. */
    private static final Set<Long> COLUMNS = new HashSet<>();

    static {
        var todo = new ArrayDeque<Spot>();
        Spot start = spot(Show.SPAWN);
        PATH.add(start); todo.add(start);
        for (Spot from; (from = todo.poll()) != null; )
            for (int[] way : new int[][]{{1, 0}, {-1, 0}, {0, 1}, {0, -1}})
                for (int up = 1; up >= -1; up--) {
                    Spot to = new Spot(from.x + way[0], from.y + up, from.z + way[1]);
                    if (!stands(to) || up > 0 && solid(from.x, from.y + 2, from.z) || up < 0 && solid(to.x, to.y + 2, to.z)) continue;
                    if (PATH.add(to)) todo.add(to);
                    break;
                }
        for (Spot spot : PATH) { COLUMNS.add(column(spot.x, spot.z)); if (free(spot)) FREE.add(spot); }
    }

    private static Spot spot(Pos at) { return new Spot(at.blockX(), (int) Math.ceil(at.y() - 0.1), at.blockZ()); }
    private static boolean solid(int x, int y, int z) { Block block = City.at(x, y, z); return block != null && block.solid(); }

    private static boolean stands(Spot at) {
        if (at.x < City.QUARTER + 50 && wild(at) || !solid(at.x, at.y - 1, at.z) || solid(at.x, at.y, at.z) || solid(at.x, at.y + 1, at.z)) return false;
        String floor = City.at(at.x, at.y - 1, at.z).name();
        if (floor.endsWith("_leaves") || floor.endsWith("_wall") || floor.endsWith("_bars") || floor.endsWith("lantern") || floor.endsWith("_chain") || floor.endsWith("_rod")) return false;
        Block feet = City.at(at.x, at.y, at.z);
        return feet == null || !feet.liquid();
    }

    /** Beyond the island, and on no bridge. */
    private static boolean wild(Spot at) {
        double far = Math.hypot(at.x, at.z), off = Math.atan2(at.z, at.x) % (Math.PI / 4);
        if (off < 0) off += Math.PI / 4;
        return far > SHORE || far > ISLAND && far * Math.sin(Math.min(off, Math.PI / 4 - off)) > BRIDGE && !(at.x > City.QUARTER && Math.abs(at.z) < 60);
    }

    private static boolean free(Spot at) {
        for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) if (!PATH.contains(new Spot(at.x + x, at.y, at.z + z)) && !PATH.contains(new Spot(at.x + x, at.y - 1, at.z + z)) && !PATH.contains(new Spot(at.x + x, at.y + 1, at.z + z))) return false;
        double x = at.x + 0.5, z = at.z + 0.5;
        boolean street = Math.abs(City.height(x, z) + 1 - at.y) < 1;   // what stands in the way is known only there
        if (street && x < City.GRID_X + 1 && Math.hypot(x, z) > 62) return City.OBSTACLES.stream().noneMatch(one -> Math.hypot(x - one[0], z - one[1]) < one[2] + 0.6);
        return !street || !City.blocked(x, z, 0.6);
    }

    /** Whether somebody whose feet are here is on the path: also on a bench, a step or a railing beside it. */
    static boolean holds(Pos at) {
        Spot here = spot(at);
        for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) for (int y = -2; y <= 1; y++) if (PATH.contains(new Spot(here.x + x, here.y + y, here.z + z))) return true;
        return false;
    }

    /** How far beyond the path somebody may get in the air, in blocks. */
    static final int BEYOND = 8;
    /** Whether there is no path within {@link #BEYOND} blocks, over or under here or to any side. */
    static boolean far(Pos at) {
        int middleX = at.blockX(), middleZ = at.blockZ();
        for (int x = -BEYOND; x <= BEYOND; x++) for (int z = -BEYOND; z <= BEYOND; z++)
            if (x * x + z * z <= BEYOND * BEYOND && COLUMNS.contains(column(middleX + x, middleZ + z))) return false;
        return true;
    }
    private static long column(int x, int z) { return (long) x << 32 | z & 0xffffffffL; }

    /** The nearest place to this one where somebody can be put, looking the same way, among those that will do. */
    static Pos back(Pos from, Predicate<Pos> will) {
        Pos best = null;
        double nearest = Double.MAX_VALUE;
        for (Spot spot : FREE) {
            double far = Math.pow(spot.x + 0.5 - from.x(), 2) + Math.pow(spot.z + 0.5 - from.z(), 2) + 9 * Math.pow(spot.y - from.y(), 2);
            if (far >= nearest) continue;
            Pos at = new Pos(spot.x + 0.5, spot.y - 1 + City.at(spot.x, spot.y - 1, spot.z).registry().collisionShape().relativeEnd().y(), spot.z + 0.5, from.yaw(), 0);
            if (!will.test(at)) continue;
            best = at; nearest = far;
        }
        return best == null ? Show.SPAWN.withYaw(from.yaw()) : best;
    }

    /** Works all of it out, if that has not been done yet: it takes a moment. */
    static void find() {}
}
