package showcase;

import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.Entity;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.metadata.display.BlockDisplayMeta;
import net.minestom.server.instance.Instance;
import net.minestom.server.instance.block.Block;

import java.util.ArrayList;
import java.util.List;

/**
 * The hanging lights: strings that sag from wall to wall where the city has no street lamps, and one lantern on a chain
 * in every arch and under the bridges. A string is made of block displays, everything else of blocks. {@link City} paints the blocks
 * last of all, so that nothing that measures the city sees them.
 */
final class Lights {
    /** One block of a string: where it is, its size, and how it is turned. */
    record Piece(Block block, Vec at, Vec size, float[] turn, int light) {}

    private static final List<Piece> PIECES = new ArrayList<>();
    private static final int DOWN = 4;
    /** The thickness of a string and the size of its lanterns, in blocks; the most a chain is stretched along the string. */
    private static final double THICK = 0.62, LAMP = 0.72, LINK = 1.5;
    /** A display gives no light: at every lantern of a string there is a light block of this level. */
    private static final int GLOW = 14;

    private Lights() {}

    static void hang() {
        for (int out = -1; out <= 1; out += 2) {
            // the north and the south avenue between the ring and the outer gate
            string(new int[] {-8, 13, out * 73, City.EAST}, new int[] {8, 12, out * 77, City.WEST}, 2.1, 5);
            string(new int[] {-9, 12, out * 90, City.EAST}, new int[] {8, 13, out * 86, City.WEST}, 1.8, 5);
            // the yards behind the houses on both sides of them
            string(new int[] {38, 11, out * 84, City.EAST}, new int[] {47, 12, out * 80, City.WEST}, 1.2, 3);
            string(new int[] {-38, 12, out * 79, City.WEST}, new int[] {-47, 11, out * 85, City.EAST}, 1.3, 3);
            // the side streets behind the eastern quarter
            int north = out < 0 ? City.NORTH : City.SOUTH, south = City.opposite(north);
            string(new int[] {84, 11, out * 38, north}, new int[] {80, 11, out * 47, south}, 1.1, 3);
        }
        string(new int[] {89, 12, -38, City.NORTH}, new int[] {90, 11, -47, City.SOUTH}, 1.0, 3);
        underBridges();
    }

    /** One lantern in the middle of every arch, all on chains of the same length. */
    private static void underBridges() {
        for (int x : new int[] {139, 153, 167}) drop(x, 0, 12, 2);
        // the footbridge, over the street and over the lower street
        int c = City.bend(96);
        drop(96, 8, c - 2, 2);
        drop(96, 3, c + 14, 2);
        // the arches round the square; two of them are walled up by the wings of the palace
        for (int i = 0; i < 32; i++) {
            double a = Math.toRadians(i * 11.25), r = City.CHANNEL_RADIUS;
            int x = (int) Math.round(r * Math.cos(a)), z = (int) Math.round(r * Math.sin(a));
            if (Math.abs(i * 11.25 - 180) >= City.PALACE && City.empty(x, 10, z)) drop(x, 10, z, 2);
        }
        // the gate in the terrace
        for (int z = -61; z <= -55; z += 3) drop(0, 7, z, 0);
    }

    /** A lantern on a chain of this many blocks, from a copper plate in whatever is above. */
    private static void drop(int x, int from, int z, int links) {
        int y = under(x, from, z)[1];
        holder(x, y, z);
        for (int k = 1; k <= links; k++) City.set(x, y - k, z, City.CHAIN);
        City.set(x, y - links - 1, z, City.HANGING);
    }

    /** The first block above this place, held from below. */
    private static int[] under(int x, int y, int z) {
        while (y < City.TOP && City.empty(x, y, z)) y++;
        return new int[] {x, y, z, DOWN};
    }

    /** Copper where a string or a chain is fastened, in the shape of the block that was there. */
    private static void holder(int x, int y, int z) {
        Block was = City.get(x, y, z);
        if (was.air()) throw new IllegalStateException("Nothing to hang a light from at " + x + " " + y + " " + z);
        City.set(x, y, z, City.isStairs(was) ? City.BRONZE.step[0].withProperties(was.properties()) : was.name().endsWith("_slab") ? City.BRONZE.low.withProperties(was.properties()) : City.BRONZE.full);
    }

    /** The middle of the side of a block that looks this way. */
    private static Vec side(int[] at) {
        Block block = City.get(at[0], at[1], at[2]);
        if (at[3] == DOWN) return new Vec(at[0] + 0.5, at[1], at[2] + 0.5);
        double up = City.isStairs(block) && "top".equals(block.getProperty("half")) ? 0.75 : 0.5;
        return new Vec(at[0] + 0.5 + City.DX[at[3]] * 0.5, at[1] + up, at[2] + 0.5 + City.DZ[at[3]] * 0.5);
    }

    /** A string between two blocks, given as {x, y, z, side}, that sags this far in its middle, with lanterns at even distances. */
    private static void string(int[] from, int[] to, double sag, int lanterns) {
        holder(from[0], from[1], from[2]);
        holder(to[0], to[1], to[2]);
        Vec a = side(from), b = side(to);
        int links = (int) Math.ceil(a.distance(b) * 1.03 / LINK);
        for (int i = 0; i < links; i++) {
            Vec p = along(a, b, sag, i / (double) links), way = along(a, b, sag, (i + 1.0) / links).sub(p);
            // a chain stands upright: turned about the level line across the string
            double long_ = way.length(), half = Math.acos(way.y() / long_) / 2, flat = Math.hypot(way.x(), way.z());
            float[] turn = {(float) (way.z() / flat * Math.sin(half)), 0, (float) (-way.x() / flat * Math.sin(half)), (float) Math.cos(half)};
            PIECES.add(new Piece(City.CHAIN, p, new Vec(THICK, long_ * 1.02, THICK), turn, 9));
        }
        for (int i = 1; i <= lanterns; i++) {
            Vec p = along(a, b, sag, (i - 0.5) / lanterns);
            double turn = (City.chance(p.blockX(), i, p.blockZ()) - 0.5) * 0.9 + Math.atan2(b.x() - a.x(), b.z() - a.z());
            PIECES.add(new Piece(City.HANGING, p, new Vec(LAMP), new float[] {0, (float) Math.sin(turn / 2), 0, (float) Math.cos(turn / 2)}, 15));
            Vec lamp = p.sub(0, LAMP / 2, 0);
            if (City.empty(lamp.blockX(), lamp.blockY(), lamp.blockZ())) City.set(lamp.blockX(), lamp.blockY(), lamp.blockZ(), Block.LIGHT.withProperty("level", String.valueOf(GLOW)));
        }
    }

    private static Vec along(Vec a, Vec b, double sag, double t) { return a.lerp(b, t).sub(0, 4 * sag * t * (1 - t), 0); }

    /** Where the corner of a piece's block goes, from where the piece is: a chain is held by the middle of its foot, a lantern by its top. */
    static Vec corner(Piece piece) {
        double x = -piece.size.x() / 2, y = piece.block == City.HANGING ? -piece.size.y() : 0, z = -piece.size.z() / 2;
        Vec q = new Vec(piece.turn[0], piece.turn[1], piece.turn[2]), v = new Vec(x, y, z), t = q.cross(v).mul(2);
        return v.add(t.mul(piece.turn[3])).add(q.cross(t));
    }

    static List<Piece> pieces() { return PIECES; }

    /** The strings of one world. They never move, so they are not ticked. */
    static void spawn(Instance instance) {
        for (Piece piece : PIECES) {
            Entity display = new Entity(EntityType.BLOCK_DISPLAY) { @Override public void tick(long time) {} };
            display.setNoGravity(true);
            BlockDisplayMeta meta = (BlockDisplayMeta) display.getEntityMeta();
            meta.setBlockState(piece.block);
            meta.setScale(piece.size);
            meta.setLeftRotation(piece.turn);
            meta.setTranslation(corner(piece));
            // Its own light: where it is fastened it would take the dark of the wall.
            meta.setBrightness(piece.light, 15);
            meta.setViewRange(1.2f);
            display.setInstance(instance, piece.at.asPos());
        }
    }
}
