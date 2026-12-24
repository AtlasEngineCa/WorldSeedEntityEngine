package showcase;

import net.minestom.server.coordinate.Point;
import net.minestom.server.instance.block.Block;
import net.minestom.server.instance.generator.GenerationUnit;
import net.minestom.server.instance.generator.Generator;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The gear city: a clockwork capital on a round island in a lake. The plaza is a planetary gear drawn in paving, a
 * raised water channel on arches runs round it, eight avenues lead out, and the palace stands in the west with a
 * gigantic gear behind it like a rising sun.
 *
 * <p>The whole city is painted once, in a fixed order, into an array of block states when the class is first used
 * (about a second). After that every method only reads, so all of it is safe to call from any thread.
 */
public final class City {
  /** A model that belongs to the city. y is where its feet are, yaw the Minecraft yaw its front looks along. */
  public record Prop(String model, String clip, double x, double y, double z, double yaw, float scale) {}

  /** A place where something can happen. yaw is where the one who stands there looks. */
  public record Spot(String kind, double x, double y, double z, double yaw) {}

  /** The middle of the raised channel, and the height of its water. */
  public static final double CHANNEL_RADIUS = 68, CHANNEL_Y = 21;

  // ---------------------------------------------------------------- the canvas

  static final int R = 200, N = 2 * R, BOTTOM = -10, H = 130, TOP = BOTTOM + H;
  static final short[] CELLS = new short[N * N * H];
  static Block[] palette = new Block[256];
  static int colours;
  static short[] indexOfState = new short[1 << 16];
  static final List<Prop> PROPS = new ArrayList<>();
  /** Things that stand in the way of creatures, as {x, z, radius}. */
  static final List<double[]> OBSTACLES = new ArrayList<>();

  /** Adds a model. */
  static void prop(String model, String clip, double x, double y, double z, double yaw, double scale) {
    PROPS.add(new Prop(model, clip, x, y, z, yaw, (float) scale));
  }

  /** Says that something round stands in the way of creatures. */
  static void obstacle(double x, double z, double radius) {
    OBSTACLES.add(new double[] {x, z, radius});
  }

  static int cell(int x, int y, int z) {
    return ((y - BOTTOM) * N + z + R) * N + x + R;
  }

  static boolean inside(int x, int y, int z) {
    return x >= -R && x < R && z >= -R && z < R && y >= BOTTOM && y < TOP;
  }

  static short index(Block block) {
    int state = block.stateId();
    if (state >= indexOfState.length) indexOfState = Arrays.copyOf(indexOfState, state + 1024);
    short i = indexOfState[state];
    if (i == 0 && state != 0) {
      if (++colours >= palette.length) palette = Arrays.copyOf(palette, palette.length * 2);
      palette[i = (short) colours] = block;
      indexOfState[state] = i;
    }
    return i;
  }

  static void set(int x, int y, int z, Block block) {
    if (!inside(x, y, z)) return;
    int c = cell(x, y, z);
    CELLS[c] = index(block);
    if (owner != null) owner[c] = (short) making;
  }

  static Block get(int x, int y, int z) {
    return inside(x, y, z) ? palette[CELLS[cell(x, y, z)]] : Block.AIR;
  }

  static boolean empty(int x, int y, int z) {
    return !inside(x, y, z) || CELLS[cell(x, y, z)] == 0;
  }

  static void box(int x0, int y0, int z0, int x1, int y1, int z1, Block block) {
    for (int y = y0; y <= y1; y++)
      for (int z = Math.min(z0, z1); z <= Math.max(z0, z1); z++)
        for (int x = Math.min(x0, x1); x <= Math.max(x0, x1); x++) set(x, y, z, block);
  }

  // ---------------------------------------------------------------- directions and materials

  static final int NORTH = 0, EAST = 1, SOUTH = 2, WEST = 3;
  static final int[] DX = {0, 1, 0, -1}, DZ = {-1, 0, 1, 0};
  static final String[] DIR = {"north", "east", "south", "west"};
  static final double[] YAW = {180, -90, 0, 90};

  static int opposite(int dir) {
    return dir + 2 & 3;
  }

  static Block named(String name) {
    Block block = Block.fromKey("minecraft:" + name);
    if (block == null) throw new IllegalStateException("no block " + name);
    return block;
  }

  /** A building material with its stairs and slabs. */
  static final class Mat {
    final Block full, low, high;
    final Block[] step = new Block[4], under = new Block[4];

    Mat(String full, String base) {
      this.full = named(full);
      Block slab = named(base + "_slab"), stairs = named(base + "_stairs");
      low = slab.withProperty("type", "bottom");
      high = slab.withProperty("type", "top");
      for (int d = 0; d < 4; d++) {
        step[d] = stairs.withProperty("facing", DIR[d]).withProperty("half", "bottom");
        under[d] = stairs.withProperty("facing", DIR[d]).withProperty("half", "top");
      }
    }
  }

  static final Mat QUARTZ = new Mat("smooth_quartz", "smooth_quartz");
  static final Mat ASHLAR = new Mat("polished_calcite_bricks", "polished_calcite_brick");
  static final Mat CALCITE = new Mat("calcite", "calcite");
  static final Mat SAND = new Mat("smooth_sandstone", "smooth_sandstone");
  static final Mat DIORITE = new Mat("polished_diorite", "polished_diorite");
  static final Mat GREEN = new Mat("waxed_oxidized_cut_copper", "waxed_oxidized_cut_copper");
  static final Mat OLIVE = new Mat("waxed_weathered_cut_copper", "waxed_weathered_cut_copper");
  static final Mat BRONZE = new Mat("waxed_exposed_cut_copper", "waxed_exposed_cut_copper");
  static final Mat COPPER = new Mat("waxed_cut_copper", "waxed_cut_copper");
  static final Mat TEAL = new Mat("dark_prismarine", "dark_prismarine");

  static final Block AIR = Block.AIR;
  static final Block GOLD = Block.GOLD_BLOCK, RAWGOLD = Block.RAW_GOLD_BLOCK;
  static final Block PILLAR = named("calcite_pillar"), QPILLAR = Block.QUARTZ_PILLAR;
  static final Block ROSE = Block.WHITE_TERRACOTTA, STONE = Block.MUSHROOM_STEM;
  static final Block GLASS = Block.CYAN_STAINED_GLASS, PALEGLASS = Block.LIGHT_BLUE_STAINED_GLASS;
  static final Block PANE = Block.CYAN_STAINED_GLASS_PANE;
  static final Block WARM = Block.OCHRE_FROGLIGHT, SEA = Block.SEA_LANTERN, PEARL = Block.PEARLESCENT_FROGLIGHT;
  static final Block VERDIGRIS = named("waxed_oxidized_copper"), RED = named("waxed_copper_block"), TUBE = named("waxed_exposed_copper");
  static final Block GRATE = named("waxed_oxidized_copper_grate"), CHISELED = named("waxed_oxidized_chiseled_copper");
  static final Block BULB = named("waxed_copper_bulb").withProperty("lit", "true");
  static final Block LANTERN = named("waxed_copper_lantern"), HANGING = LANTERN.withProperty("hanging", "true");
  static final Block CHAIN = named("waxed_oxidized_copper_chain"), BARS = named("waxed_oxidized_copper_bars");
  static final Block ROD = Block.LIGHTNING_ROD, WALL = named("polished_calcite_brick_wall");
  static final Block WATER = Block.WATER, FALL = Block.WATER.withProperty("level", "8");
  static final Block LEAVES = Block.SPRUCE_LEAVES.withProperty("persistent", "true");
  static final Block LEAF2 = Block.JUNGLE_LEAVES.withProperty("persistent", "true");
  static final Block HEDGE = Block.AZALEA_LEAVES.withProperty("persistent", "true");
  static final Block BLOOM = Block.FLOWERING_AZALEA_LEAVES.withProperty("persistent", "true");
  static final Block GRASS = Block.GRASS_BLOCK, MOSS = Block.MOSS_BLOCK;
  static final Block DARK = Block.CYAN_TERRACOTTA;
  static final Block BLUE = Block.BLUE_WOOL, SKYBLUE = Block.LIGHT_BLUE_WOOL;

  /** A fixed random number from 0 to 1 for a place. */
  static double chance(int x, int y, int z) {
    int h = x * 374761393 + y * 1103515245 + z * 668265263;
    h = (h ^ h >>> 13) * 1274126177;
    h = (h ^ h >>> 16) * 0x45d9f3b;
    return (h >>> 8 & 0xffff) / 65536.0;
  }

  static double noise(double x, double z, int seed) {
    int i = (int) Math.floor(x), k = (int) Math.floor(z);
    double a = x - i, b = z - k;
    a = a * a * (3 - 2 * a);
    b = b * b * (3 - 2 * b);
    return (chance(i, seed, k) * (1 - a) + chance(i + 1, seed, k) * a) * (1 - b)
        + (chance(i, seed, k + 1) * (1 - a) + chance(i + 1, seed, k + 1) * a) * b;
  }

  static double degrees(double x, double z) {
    double a = Math.toDegrees(Math.atan2(z, x));
    return a < 0 ? a + 360 : a;
  }

  /** The distance in degrees from the nearest multiple of step, from -step/2 to step/2. */
  static double off(double angle, double step) {
    return angle - Math.rint(angle / step) * step;
  }

  // ---------------------------------------------------------------- ground and paving

  /** The radius of a gear's edge in the direction t, counted in teeth. */
  static double gearEdge(double pitch, double t, double tooth) {
    double f = Math.abs(t - Math.rint(t));
    return pitch + Math.clamp((0.25 - f) * 9, -1, 1) * tooth;
  }

  /** Which gear of the mosaic a place belongs to: 0 none, 1 the sun gear, 2 a planet, 3 the ring gear. */
  static int gearAt(double x, double z) {
    double r = Math.hypot(x, z), a = degrees(x, z);
    if (r < gearEdge(21, a / 15, 1.7)) return 1;
    if (r > gearEdge(35, a / 9, 1.6)) return 3;
    double pa = Math.toRadians(Math.floor(a / 45) * 45 + 22.5), qx = x - 28 * Math.cos(pa), qz = z - 28 * Math.sin(pa);
    return Math.hypot(qx, qz) < gearEdge(7, Math.toDegrees(Math.atan2(qz, qx) - pa) / 45, 1.6) ? 2 : 0;
  }

  static Block paving(int x, int z) {
    double r = Math.hypot(x, z), a = degrees(x, z);
    int gear = r > 37 ? 3 : gearAt(x, z);
    boolean edge = false;
    if (r < 38 && gear != 0) for (int d = 0; d < 4; d++) edge |= gearAt(x + DX[d], z + DZ[d]) != gear;
    if (edge) return gear == 3 ? GREEN.full : gear == 2 ? OLIVE.full : COPPER.full;
    double turn = Math.PI / 180 * r;
    switch (gear) {
      case 1 -> {
        if (r > 17) return ROSE;
        if (r > 16) return COPPER.full;
        if (r < 5.4) return QUARTZ.full;
        if (r < 6.5) return COPPER.full;
        double spoke = Math.abs(off(a, 45)) * turn;
        if (spoke < 1.6 || r < 7.6 || r > 14.8) return ROSE;
        return spoke < 2.6 ? COPPER.full : QUARTZ.full;
      }
      case 2 -> {
        double pa = Math.toRadians(Math.floor(a / 45) * 45 + 22.5), q = Math.hypot(x - 28 * Math.cos(pa), z - 28 * Math.sin(pa));
        return q < 1.5 ? PEARL : q < 2.7 ? OLIVE.full : STONE;
      }
      case 3 -> {
        double lane = lane(x, z);
        if (r < 37.6) return QUARTZ.full;
        if (r < 38.6) return GREEN.full;
        // a small gear where each avenue comes in
        double ga = Math.toRadians(Math.rint(a / 45) * 45), gx = x - 42 * Math.cos(ga), gz = z - 42 * Math.sin(ga), g = Math.hypot(gx, gz);
        double e = gearEdge(3.9, (Math.toDegrees(Math.atan2(gz, gx) - ga)) / 45, 0.9);
        if (g < e + 1.199) return g < 1.5 || g >= e ? QUARTZ.full : ROSE;
        if (lane < 3) return ROSE;
        if (lane < 4) return QUARTZ.full;
        return r > 45 ? QUARTZ.full : STONE;
      }
      default -> {
        return CALCITE.full;
      }
    }
  }

  /** How far a place is from the middle of the nearest avenue. */
  static double lane(double x, double z) {
    double a = Math.toRadians(off(degrees(x, z), 45));
    return Math.rint(Math.abs(Math.hypot(x, z) * Math.sin(a)) * 1e6) / 1e6; // whole numbers come out whole
  }

  /** The floor of the plaza and the steps round it. Halves are slabs. */
  static double step(double r) {
    return r < 46 ? 0 : Centre.tread(r);
  }

  static final int ISLAND = 110, LAKE = -3;

  static void ground() {
    for (int z = -R; z < R; z++)
      for (int x = -R; x < R; x++) {
        double r = Math.hypot(x, z);
        if (r > 190) continue;
        if (r <= ISLAND) {
          double h = step(r);
          int y = (int) h;
          for (int k = BOTTOM; k < y; k++) set(x, k, z, k < LAKE || r > ISLAND - 2 ? Block.STONE : STONE);
          set(x, y, z, r < 46 ? paving(x, z) : outerPaving(x, z, r));
          if (h > y) set(x, y + 1, z, lane(x, z) < 4 ? QUARTZ.low : CALCITE.low);
        } else {
          set(x, BOTTOM, z, Block.SAND);
          for (int k = BOTTOM + 1; k <= LAKE; k++) set(x, k, z, WATER);
        }
      }
  }

  static Block outerPaving(int x, int z, double r) {
    double lane = lane(x, z), a = degrees(x, z);
    if (lane < 4) return lane >= 3 ? QUARTZ.full : ROSE;
    double turn = Math.PI / 180 * r;
    if (r < 62) {
      double in = (r - 46) % 4;
      if (in >= 1 && in < 2 && Math.abs(off(a - 11.25, 22.5)) * turn < 0.71) return WARM;
      return in < 1 ? CALCITE.full : STONE;
    }
    if (r < 63.2) return QUARTZ.full;
    if (r < 73) return Math.floorMod(x, 4) == 0 || Math.floorMod(z, 4) == 0 ? QUARTZ.full : STONE;
    if (r > ISLAND - 1.2) return QUARTZ.full;
    if (r > 104) return Math.abs(off(a, 3)) * turn < 0.5 ? QUARTZ.full : STONE;
    return Math.floorMod(x + z, 6) == 0 || Math.floorMod(x - z, 6) == 0 ? CALCITE.full : STONE;
  }

  // ---------------------------------------------------------------- walls

  /** One side of a building: a runs along the wall to the viewer's right, d out of the wall towards the viewer. */
  record Face(int x, int z, int out) {
    int px(int a, int d) {
      return x + DX[along()] * a + DX[out] * d;
    }

    int pz(int a, int d) {
      return z + DZ[along()] * a + DZ[out] * d;
    }

    int along() {
      return out + 3 & 3;
    }

    void put(int a, int y, int d, Block b) {
      set(px(a, d), y, pz(a, d), b);
    }
  }

  static Face face(int x0, int z0, int x1, int z1, int out) {
    return switch (out) {
      case NORTH -> new Face(x1, z0, out);
      case EAST -> new Face(x1, z1, out);
      case SOUTH -> new Face(x0, z1, out);
      default -> new Face(x0, z0, out);
    };
  }

  /** How a building looks. */
  static final class Look {
    Mat trim = QUARTZ, roof = GREEN;
    Block wall = STONE, base = ASHLAR.full, panel = ROSE, pier = QPILLAR;
    double lit = 0.6;
    int storey = 6;

    Look wall(Block wall, Block panel) {
      this.wall = wall;
      this.panel = panel;
      return this;
    }

    Look roof(Mat roof) {
      this.roof = roof;
      return this;
    }

    Look trim(Mat trim) {
      this.trim = trim;
      return this;
    }
  }

  /** A window as it was meant, and the wall it is in. */
  private record Window(Face f, int a0, int w, int y0, int h, Look look, boolean arched, Block wall) {}
  private record Tower(int cx, int cz, double r, int y0, int y1, int flutes, Look look) {}
  private static final List<Window> WINDOWS = new ArrayList<>();
  /** A window in a roof, and the roof that was there before it. */
  private record Dormer(Face f, int c, int y, Block[] roof) {}
  private static final List<Tower> TOWERS = new ArrayList<>();
  private static final List<Dormer> DORMERS = new ArrayList<>();
  /** The window each cell was painted by, counted from 1, and the one being painted. Windows in roofs count from -1 down. Only while the city is painted. */
  private static short[] owner = new short[CELLS.length];
  private static int making;

  /** A tall window with a round head, set back into the wall. Its light is behind the glass. */
  static void window(Face f, int a0, int w, int y0, int h, Look look, boolean arched) {
    WINDOWS.add(new Window(f, a0, w, y0, h, look, arched, get(f.px(a0, 0), y0 + 1, f.pz(a0, 0))));
    making = WINDOWS.size();
    glaze(f, a0, w, y0, h, look, arched);
    making = 0;
  }

  private static void glaze(Face f, int a0, int w, int y0, int h, Look look, boolean arched) {
    boolean lit = chance(f.px(a0, 0), y0, f.pz(a0, 0)) < look.lit;
    for (int a = a0; a < a0 + w; a++)
      for (int y = y0; y < y0 + h; y++) {
        boolean middle = w >= 3 && (a - a0) * 2 == w - 1;
        f.put(a, y, 0, AIR);
        f.put(a, y, -1, y == y0 + h - 1 || !(middle && w >= 5) ? GLASS : VERDIGRIS);
        f.put(a, y, -2, lit ? (y - y0) % 3 == 1 ? WARM : ROSE : DARK);
      }
    if (arched && w >= 2) {
      int top = y0 + h - 1;
      f.put(a0, top, 0, QUARTZ.under[opposite(f.along())]);
      f.put(a0 + w - 1, top, 0, QUARTZ.under[f.along()]);
      if (w >= 5) {
        f.put(a0, top - 1, 0, QUARTZ.under[opposite(f.along())]);
        f.put(a0 + w - 1, top - 1, 0, QUARTZ.under[f.along()]);
        f.put(a0, top, 0, look.wall);
        f.put(a0 + w - 1, top, 0, look.wall);
        f.put(a0 + 1, top, 0, QUARTZ.under[opposite(f.along())]);
        f.put(a0 + w - 2, top, 0, QUARTZ.under[f.along()]);
      }
    }
    for (int a = a0; a < a0 + w; a++) f.put(a, y0, 0, look.trim.low);
  }

  /**
   * Houses, towers and roofs run into each other, and cut windows. What is left of one is made a smaller window, a block
   * away from what cut it, or walled up where that has no room. The slots of the towers likewise, row by row.
   */
  private static void mend() {
    for (Tower t : TOWERS) for (int i = 0; i < t.flutes; i++) mend(t, i);
    for (int i = 0; i < WINDOWS.size(); i++) mend(WINDOWS.get(i), i + 1);
    for (int i = 0; i < DORMERS.size(); i++) mend(DORMERS.get(i), -i - 1);
    owner = null;
  }

  private static void mend(Window v, int me) {
    Face f = v.f;
    boolean[][] whole = new boolean[v.w][v.h];
    int left = 0;
    for (int a = 0; a < v.w; a++)
      for (int k = 0; k < v.h; k++) {
        whole[a][k] = owns(me, f, v.a0 + a, v.y0 + k, 0) && owns(me, f, v.a0 + a, v.y0 + k, -1) && !hides(f.px(v.a0 + a, 1), v.y0 + Math.max(1, k), f.pz(v.a0 + a, 1));   // a low wall before the sill is no harm
        if (whole[a][k]) left++;
      }
    if (left == v.w * v.h) return;
    int a0 = 0, w = 0, k0 = 0, h = 0;
    for (int a = 0; a < v.w; a++)
      for (int b = a + Math.min(2, v.w); b <= v.w; b++)
        for (int k = 0; k < v.h; k++)
          for (int t = k + 3; t <= v.h; t++)
            if ((b - a) * (t - k) > w * h && all(whole, a, b, k, t) && (a == 0 || all(whole, a - 1, a, k, t)) && (b == v.w || all(whole, b, b + 1, k, t))) {
              a0 = a; w = b - a; k0 = k; h = t - k;
            }
    for (int a = v.a0; a < v.a0 + v.w; a++)
      for (int y = v.y0; y < v.y0 + v.h; y++) for (int d = 0; d > -2; d--) if (owns(me, f, a, y, d)) f.put(a, y, d, v.wall);
    if (w > 0) glaze(f, v.a0 + a0, w, v.y0 + k0, h, v.look, v.arched);
  }

  private static void mend(Tower t, int flute) {
    List<int[]> slot = new ArrayList<>();
    int n = (int) Math.ceil(t.r);
    double step = 360.0 / t.flutes;
    for (int z = -n; z <= n; z++)
      for (int x = -n; x <= n; x++) {
        double d = Math.hypot(x, z), a = degrees(x, z);
        if (d > t.r - 0.7 && d <= t.r + 0.3 && Math.abs(off(a - flute * step, 360)) / step * 2 <= 0.52)
          slot.add(new int[] {t.cx + x, t.cz + z});
      }
    boolean[] clear = new boolean[t.y1 - t.y0 + 1];
    for (int y = t.y0 + 3; y <= t.y1 - 3; y++) {
      boolean open = true;
      for (int[] at : slot) {
        open &= !hides(at[0], y, at[1]);
        for (int d = 0; d < 4; d++) {
          int x = at[0] + DX[d], z = at[1] + DZ[d];
          if (Math.hypot(x - t.cx, z - t.cz) > t.r + 0.3) open &= !hides(x, y, z) && owner[cell(x, y, z)] <= 0;   // nor before a window
        }
      }
      clear[y - t.y0] = open;
    }
    for (int y = t.y0 + 3, end; y <= t.y1 - 3; y = end) {
      end = y + 1;
      if ((t.y1 - y) % 13 == 0) continue;   // a course runs through here
      while (end <= t.y1 - 3 && (t.y1 - end) % 13 != 0 && clear[end - t.y0] == clear[y - t.y0]) end++;
      if (clear[y - t.y0] && end - y >= 3) continue;
      for (int k = y; k < end; k++) for (int[] at : slot) if (!hides(at[0], k, at[1])) set(at[0], k, at[1], t.look.wall);
    }
  }

  /** A window in a roof stays as it is or goes: it is too small to be cut down. */
  private static void mend(Dormer v, int me) {
    if (v.y < 8) return;   // without its window one could climb the low roof beside the terrace
    boolean whole = true;
    for (int a = v.c - 1; a <= v.c + 1; a++)
      for (int k = 0; k < 4; k++) whole &= owns(me, v.f, a, v.y + k, 0) && (k < 2 || !hides(v.f.px(a, 1), v.y + k, v.f.pz(a, 1)));   // the balustrade before it is no harm
    if (whole) return;
    for (int i = 0; i < v.roof.length; i++) if (owns(me, v.f, v.c - 1 + i % 3, v.y + i / 9, i / 3 % 3 - 2)) v.f.put(v.c - 1 + i % 3, v.y + i / 9, i / 3 % 3 - 2, v.roof[i]);
  }

  private static Block[] dormer(Face f, int c, int y) {
    Block[] all = new Block[54];
    for (int i = 0; i < all.length; i++) all[i] = get(f.px(c - 1 + i % 3, i / 3 % 3 - 2), y + i / 9, f.pz(c - 1 + i % 3, i / 3 % 3 - 2));
    return all;
  }

  private static boolean all(boolean[][] whole, int a0, int a1, int k0, int k1) {
    for (int a = a0; a < a1; a++) for (int k = k0; k < k1; k++) if (!whole[a][k]) return false;
    return true;
  }

  private static boolean owns(int me, Face f, int a, int y, int d) {
    return inside(f.px(a, d), y, f.pz(a, d)) && owner[cell(f.px(a, d), y, f.pz(a, d))] == me;
  }

  /** Whether what is here is part of a building, and not a plant or a moulding. */
  private static boolean hides(int x, int y, int z) {
    String name = get(x, y, z).name();
    return get(x, y, z).registry().occludes() && !name.endsWith("_slab") && !name.endsWith("_stairs") && !name.endsWith("_wall") && !name.endsWith("_leaves") && !name.endsWith("_log");
  }

  /** Dresses one side of a building with pilasters, recessed windows and cornices. */
  static void facade(Face f, int w, int y0, int floors, Look look, int bay) {
    int n = Math.max(1, (int) Math.round((w - 1) / (double) bay)), top = y0 + floors * look.storey;
    int[] piers = new int[n + 1];
    for (int i = 0; i <= n; i++) {
      int j = Math.min(i, n - i), p = (int) Math.round(j * (w - 1) / (double) n);
      piers[i] = i <= n - i ? p : w - 1 - p;
    }
    for (int i = 0; i < n; i++) {
      int a0 = piers[i] + 1, bw = piers[i + 1] - piers[i] - 1, m = bw >= 5 ? 1 : 0;
      if (bw < 1) continue;
      for (int k = 0; k < floors; k++) {
        int y = y0 + k * look.storey;
        // at a corner the light behind one window would stand in the glass of the next
        int l = m == 0 && i == 0 ? 1 : m, ww = bw - l - (m == 0 && i == n - 1 ? 1 : m);
        if (k == 0) window(f, a0 + l, ww, y, look.storey - 1, look, true);
        else {
          for (int a = a0; a < a0 + bw; a++) f.put(a, y, 0, look.panel);
          window(f, a0 + l, ww, y + 1, look.storey - 2, look, true);
        }
      }
    }
    for (int p : piers) {
      for (int y = y0; y < top; y++) f.put(p, y, 1, look.pier);
      f.put(p, y0, 1, look.trim.full);
      f.put(p, top - 1, 1, look.trim.under[opposite(f.out())]);
    }
    for (int k = 1; k < floors; k++) {
      int y = y0 + k * look.storey - 1;
      for (int a = 0; a < w; a++) {
        boolean pier = false;
        for (int p : piers) pier |= p == a;
        f.put(a, y, 1, pier ? look.trim.full : look.trim.high);
      }
    }
  }

  /** The projecting course at the top of a wall, all the way round. */
  static void cornice(int x0, int z0, int x1, int z1, int y, Mat mat) {
    for (int d = 0; d < 4; d++) {
      Face f = face(x0, z0, x1, z1, d);
      int w = d % 2 == 0 ? x1 - x0 + 1 : z1 - z0 + 1;
      for (int a = -1; a <= w; a++) f.put(a, y, 1, mat.under[opposite(d)]);
    }
    box(x0, y, z0, x1, y, z1, mat.full);
  }

  /** A parapet with teeth like a gear. */
  static void teeth(int x0, int z0, int x1, int z1, int y, Mat mat, Mat cap) {
    for (int d = 0; d < 4; d++) {
      Face f = face(x0, z0, x1, z1, d);
      int w = d % 2 == 0 ? x1 - x0 + 1 : z1 - z0 + 1;
      for (int a = 0; a < w; a++) {
        f.put(a, y, 0, mat.full);
        int s = Math.min(a, w - 1 - a);
        if (s % 4 < 2) {
          f.put(a, y + 1, 0, mat.full);
          f.put(a, y + 2, 0, cap.low);
        } else f.put(a, y + 1, 0, cap.low);
      }
    }
  }

  // ---------------------------------------------------------------- roofs

  /** A steep copper roof with a flat glazed top. Returns the height of the top. */
  static int mansard(int x0, int z0, int x1, int z1, int y, int h, Mat mat, boolean dormers) {
    int in = 0;
    for (int k = 0; k < h; k++) {
      int a0 = x0 + in, b0 = z0 + in, a1 = x1 - in, b1 = z1 - in;
      if (a1 - a0 < 1 || b1 - b0 < 1) return y + k;
      boolean stairs = k % 3 == 2 || k == h - 1;
      box(a0, y + k, b0, a1, y + k, b1, mat.full);
      if (stairs) {
        for (int d = 0; d < 4; d++) {
          Face f = face(a0, b0, a1, b1, d);
          int w = d % 2 == 0 ? a1 - a0 + 1 : b1 - b0 + 1;
          for (int a = 0; a < w; a++) f.put(a, y + k, 0, mat.step[opposite(d)]);
        }
      } else {
        Block rib = mat == TEAL ? GREEN.full : TEAL.full;
        for (int d = 0; d < 4; d++) {
          Face f = face(a0, b0, a1, b1, d);
          f.put(0, y + k, 0, rib);
          int w = d % 2 == 0 ? a1 - a0 + 1 : b1 - b0 + 1;
          if (k % 3 == 1) for (int a = 1; a < w - 1; a++) f.put(a, y + k, 0, a % 2 == 0 ? VERDIGRIS : mat.full);
        }
      }
      if (stairs) {
        in++;
      }
    }
    int a0 = x0 + in, b0 = z0 + in, a1 = x1 - in, b1 = z1 - in, t = y + h;
    if (a1 - a0 >= 4 && b1 - b0 >= 4) {
      box(a0, t, b0, a1, t, b1, mat.full);
      box(a0 + 1, t, b0 + 1, a1 - 1, t, b1 - 1, VERDIGRIS);
      box(a0 + 2, t, b0 + 2, a1 - 2, t, b1 - 2, GLASS);
      box(a0 + 2, t - 1, b0 + 2, a1 - 2, t - 1, b1 - 2, SEA);
      for (int d = 0; d < 4; d++) {
        Face f = face(a0, b0, a1, b1, d);
        int w = d % 2 == 0 ? a1 - a0 + 1 : b1 - b0 + 1;
        for (int a = 0; a < w; a++) f.put(a, t + 1, 0, Math.min(a, w - 1 - a) % 3 == 0 ? BRONZE.full : BRONZE.low);
      }
    }
    if (dormers && h >= 5)
      for (int d = 0; d < 4; d++) {
        Face f = face(x0, z0, x1, z1, d);
        int w = d % 2 == 0 ? x1 - x0 + 1 : z1 - z0 + 1, n = Math.max(1, (w - 2) / 6);
        for (int i = 0; i < n; i++) {
          int j = Math.min(i, n - 1 - i), c = (int) ((j + 0.5) * w / n);
          if (i > n - 1 - i) c = w - 1 - c;
          Block[] roof = dormer(f, c, y);
          making = -DORMERS.size() - 1;
          for (int a = c - 1; a <= c + 1; a++)
            for (int k = 0; k < 4; k++) for (int e = -2; e <= 0; e++) f.put(a, y + k, e, QUARTZ.full);
          f.put(c, y + 1, 0, GLASS);
          f.put(c, y + 2, 0, GLASS);
          f.put(c, y + 1, -1, WARM);
          f.put(c, y + 2, -1, WARM);
          f.put(c - 1, y + 4, 0, mat.step[f.along()]);
          f.put(c, y + 4, 0, mat.full);
          f.put(c + 1, y + 4, 0, mat.step[opposite(f.along())]);
          f.put(c, y + 5, 0, mat.low);
          f.put(c, y + 4, -1, mat.full);
          f.put(c - 1, y + 4, -1, mat.step[f.along()]);
          f.put(c + 1, y + 4, -1, mat.step[opposite(f.along())]);
          making = 0;
          DORMERS.add(new Dormer(f, c, y, roof));
        }
      }
    return t + 1;
  }

  /** A glass barrel roof with copper ribs. It runs in the direction the front looks in; the front gable is a fan. */
  static int vault(int x0, int z0, int x1, int z1, int y, int front, Mat rib) {
    Face f = face(x0, z0, x1, z1, front);
    int w = front % 2 == 0 ? x1 - x0 + 1 : z1 - z0 + 1, len = front % 2 == 0 ? z1 - z0 + 1 : x1 - x0 + 1;
    double c = (w - 1) / 2.0, r = w / 2.0;
    for (int d = 0; d < len; d++)
      for (int a = 0; a < w; a++)
        for (int k = 0; k <= r; k++) {
          double q = Math.hypot(a - c, k + 0.3);
          if (q > r) continue;
          boolean shell = q > r - 1.25, gable = d == 0 || d == len - 1;
          double t = Math.toDegrees(Math.atan2(k + 0.3, a - c));
          if (shell) f.put(a, y + k, -d, d % 4 == 0 || gable ? rib.full : k == 0 ? rib.full : Math.abs(a - c) < 1 ? BRONZE.full : GLASS);
          else if (gable) f.put(a, y + k, -d, q < 2.2 ? GOLD : Math.abs(off(t, 30)) * Math.PI / 180 * q < 0.5 ? QUARTZ.full : GLASS);
          else if (q > r - 2.3 && d % 4 == 2 && k > 0 && Math.abs(off(t, 45)) < 8) f.put(a, y + k, -d, WARM);
          else if (d == 1 || d == len - 2) f.put(a, y + k, -d, k % 3 == 1 ? WARM : ROSE);
        }
    return y + (int) r;
  }

  static void dome(int cx, int cz, double r, int y, double tall, Mat mat, Block rib, int ribs) {
    int n = (int) Math.ceil(r);
    for (int k = 0; k <= r * tall; k++) {
      double h = k / tall, q = Math.sqrt(Math.max(0, r * r - h * h)), up = Math.sqrt(Math.max(0, r * r - (k + 1) / tall * (k + 1) / tall));
      for (int z = -n; z <= n; z++)
        for (int x = -n; x <= n; x++) {
          double d = Math.hypot(x, z);
          if (d > q + 0.2) continue;
          boolean seam = Math.abs(off(degrees(x, z), 360.0 / ribs)) * Math.PI / 180 * d < 0.6;
          set(cx + x, y + k, cz + z, d < q - 2 && d < up - 1 ? DARK : seam ? rib : mat.full);
        }
    }
    int t = y + (int) (r * tall);
    lantern(cx, t + 1, cz);
  }

  /** The little lantern room and spike on top of a dome. */
  static void lantern(int x, int y, int z) {
    box(x - 1, y - 1, z - 1, x + 1, y - 1, z + 1, BRONZE.full);
    set(x, y, z, WARM);
    set(x, y + 1, z, WARM);
    for (int d = 0; d < 4; d++) {
      set(x + DX[d], y, z + DZ[d], PANE);
      set(x + DX[d], y + 1, z + DZ[d], PANE);
      set(x + DX[d], y + 2, z + DZ[d], COPPER.step[opposite(d)]);
    }
    set(x, y + 2, z, COPPER.full);
    set(x, y + 3, z, GOLD);
    set(x, y + 4, z, ROD);
    set(x, y + 5, z, ROD);
  }

  static void chimney(int x, int y, int z, int h) {
    box(x, y, z, x + 1, y + h, z + 1, ROSE);
    box(x, y + h - 2, z, x + 1, y + h - 2, z + 1, BRONZE.full);
    box(x, y + h, z, x + 1, y + h, z + 1, BRONZE.full);
    set(x, y + h + 1, z, named("campfire").withProperty("lit", "true").withProperty("signal_fire", "true"));
  }

  // ---------------------------------------------------------------- towers

  static final int DOME = 0, PIPES = 1, GEARTOP = 2, CONE = 3, GLASSDOME = 4, SPIRE = 5;

  /** A round tower with flutes, tall slots of glass and a crown. */
  static void tower(int cx, int cz, double r, int y0, int y1, int flutes, int crown, Look look) {
    TOWERS.add(new Tower(cx, cz, r, y0, y1, flutes, look));
    int n = (int) Math.ceil(r) + 2;
    for (int z = -n; z <= n; z++)
      for (int x = -n; x <= n; x++) {
        double d = Math.hypot(x, z);
        if (d > r + 1.3) continue;
        double t = Math.abs(off(degrees(x, z), 360.0 / flutes)) / (180.0 / flutes);
        boolean pier = t > 0.52;
        for (int y = y0; y <= y1; y++) {
          int up = y - y0, left = y1 - y;
          boolean band = up <= 1 || left <= 1, course = left > 1 && left % 13 == 0, head = left < 4 || up < 3;
          if (d > r + 0.3) {
            if (left == 0 || up == 0 || left == 13) set(cx + x, y, cz + z, look.trim.full);
            continue;
          }
          if (d > r - 0.7) {
            if (band || course) set(cx + x, y, cz + z, left == 1 ? BRONZE.full : look.trim.full);
            else if (pier) set(cx + x, y, cz + z, QUARTZ.full);
            else if (head) set(cx + x, y, cz + z, look.wall);
          } else if (d > r - 1.7) set(cx + x, y, cz + z, head || course || pier ? look.wall : up % 6 == 0 ? VERDIGRIS : GLASS);
          else if (d > r - 2.7) set(cx + x, y, cz + z, y % 5 == 2 ? WARM : ROSE);
          else set(cx + x, y, cz + z, DARK);
        }
      }
    int y = y1 + 1;
    switch (crown) {
      case DOME -> dome(cx, cz, r - 0.4, y, 1.1, look.roof, TEAL.full, 8);
      case GLASSDOME -> glassDome(cx, cz, r - 0.4, y);
      case PIPES -> pipes(cx, cz, r, y, look);
      case SPIRE -> {
        // a narrower lantern storey under a tall roof
        double in = r - 1.4;
        for (int k = 0; k < 7; k++)
          for (int z = -n; z <= n; z++)
            for (int x = -n; x <= n; x++) {
              double d = Math.hypot(x, z);
              if (d > in + 0.2) continue;
              boolean slot = Math.min(Math.abs(x), Math.abs(z)) == 0 && k > 1 && k < 6;
              set(cx + x, y + k, cz + z, d < in - 1.8 ? DARK : d < in - 0.8 ? WARM : slot ? GLASS : k == 6 ? BRONZE.full : k == 0 ? look.trim.full : look.wall);
            }
        double h = r * 3;
        for (int k = 0; k <= h; k++) disc(cx, cz, (r - 0.3) * Math.pow(1 - k / h, 0.85), y + 7 + k, k % 5 == 4 ? TEAL.full : k % 5 == 3 ? VERDIGRIS : look.roof.full);
        box(cx, y + 7 + (int) h, cz, cx, y + 8 + (int) h, cz, GOLD);
        box(cx, y + 9 + (int) h, cz, cx, y + 10 + (int) h, cz, ROD);
      }
      case CONE -> {
        double h = r * 2.2;
        for (int k = 0; k <= h; k++) disc(cx, cz, (r + 0.6) * (1 - k / h), y + k, k % 6 == 5 ? OLIVE.full : look.roof.full);
        set(cx, y + (int) h + 1, cz, GOLD);
        set(cx, y + (int) h + 2, cz, ROD);
      }
      default -> gearTop(cx, cz, r, y, look);
    }
  }

  static void disc(int cx, int cz, double r, int y, Block b) {
    int n = (int) Math.ceil(r);
    for (int z = -n; z <= n; z++) for (int x = -n; x <= n; x++) if (Math.hypot(x, z) <= r + 0.2) set(cx + x, y, cz + z, b);
  }

  static void glassDome(int cx, int cz, double r, int y) {
    int n = (int) Math.ceil(r);
    for (int k = 0; k <= r; k++)
      for (int z = -n; z <= n; z++)
        for (int x = -n; x <= n; x++) {
          double d = Math.sqrt(x * x + z * z + k * k), g = Math.hypot(x, z);
          if (d > r + 0.2 || d < r - 1) continue;
          boolean seam = Math.abs(off(degrees(x, z), 45)) * Math.PI / 180 * g < 0.6;
          set(cx + x, y + k, cz + z, seam || k == 0 ? GREEN.full : GLASS);
        }
    set(cx, y, cz, WARM);
    set(cx, y + 1, cz, WARM);
    set(cx + 2, y, cz, WARM);
    set(cx - 2, y, cz, WARM);
    set(cx, y, cz + 2, WARM);
    set(cx, y, cz - 2, WARM);
    lantern(cx, y + (int) Math.round(r) + 1, cz);
  }

  /** The crown of organ pipes, highest at the front, with lit glass between them. */
  static void pipes(int cx, int cz, double r, int y, Look look) {
    int n = (int) Math.ceil(r) + 2, count = (int) Math.round(r * 0.8) * 2;
    double front = Math.rint(degrees(-cx, -cz) / 45) * 45;
    for (int z = -n; z <= n; z++)
      for (int x = -n; x <= n; x++) {
        double d = Math.hypot(x, z);
        if (d > r + 1.2) continue;
        double a = off(degrees(x, z) - front, 360) / 360 * count, f = Math.abs(a - Math.rint(a)), turn = Math.abs(Math.rint(a)) / (count / 2.0);
        boolean pipe = f < 0.3;
        int h = (int) Math.round(2 + r * (1.05 - turn * 1.0)) + (pipe ? 3 : 0);
        if (pipe && d > r - 1.2) {
          for (int i = 0; i < h; i++) set(cx + x, y + i, cz + z, i % 6 == 5 ? QUARTZ.full : QPILLAR);
          set(cx + x, y + h, cz + z, BRONZE.full);
          set(cx + x, y + h + 1, cz + z, d > r + 0.2 ? BRONZE.low : BRONZE.full);
        } else if (d > r - 1.2 && d <= r + 0.2) {
          for (int i = 0; i < h; i++) set(cx + x, y + i, cz + z, i < h - 1 && i > 0 ? GLASS : look.roof.full);
        } else if (d > r - 2.2 && d <= r - 1.2) for (int i = 0; i < h; i++) set(cx + x, y + i, cz + z, i % 4 == 2 && !pipe ? WARM : ROSE);
      }
    dome(cx, cz, r - 1.8, y, 1.0, look.roof, TEAL.full, 8);
  }

  /** A crown like a gear lying on the tower. */
  static void gearTop(int cx, int cz, double r, int y, Look look) {
    int n = (int) Math.ceil(r) + 3, teeth = Math.max(8, (int) Math.round(r * 1.1 / 4) * 4);
    for (int z = -n; z <= n; z++)
      for (int x = -n; x <= n; x++) {
        double d = Math.hypot(x, z);
        boolean tooth = Math.abs(off(degrees(x, z), 360.0 / teeth)) < 90.0 / teeth;
        if (d <= r + (tooth ? 2.2 : 0.4)) {
          set(cx + x, y, cz + z, look.trim.full);
          set(cx + x, y + 1, cz + z, d > r - 1.6 ? look.roof.full : ROSE);
          if (d > r - 1.6) set(cx + x, y + 2, cz + z, look.roof.full);
        }
      }
    dome(cx, cz, r * 0.6, y + 2, 0.9, look.roof, COPPER.full, 8);
  }

  // ---------------------------------------------------------------- buildings

  static final int MANSARD = 0, TEETH = 1, VAULT = 2, HALLDOME = 3;

  /** A whole building with four dressed sides. */
  static int house(int x0, int z0, int x1, int z1, int y0, int floors, int bay, int front, int roof, Look look) {
    int top = y0 + floors * look.storey;
    box(x0, y0, z0, x1, top - 1, z1, look.wall);
    box(x0, y0, z0, x1, y0 + look.storey - 1, z1, look.base);
    for (int d = 0; d < 4; d++) {
      Face f = face(x0, z0, x1, z1, d);
      facade(f, d % 2 == 0 ? x1 - x0 + 1 : z1 - z0 + 1, y0, floors, look, bay);
    }
    cornice(x0, z0, x1, z1, top, look.trim);
    int w = Math.min(x1 - x0, z1 - z0) + 1;
    switch (roof) {
      case MANSARD -> {
        int t = mansard(x0, z0, x1, z1, top + 1, w >= 13 ? 8 : 6, look.roof, true);
        if (chance(x0, 1, z0) < 0.7 && x0 < 40) chimney(x0 == 24 ? x1 - 3 : x0 + 2, top + 3, z1 - 3, t - top + 2); // at x 24 a tower stands at the near end
        return t;
      }
      case TEETH -> {
        teeth(x0, z0, x1, z1, top + 1, QUARTZ, look.roof);
        box(x0 + 1, top + 1, z0 + 1, x1 - 1, top + 1, z1 - 1, ROSE);
        int m = 3;
        box(x0 + m, top + 2, z0 + m, x1 - m, top + 4, z1 - m, look.wall);
        for (int d = 0; d < 4; d++) {
          Face f = face(x0 + m, z0 + m, x1 - m, z1 - m, d);
          int fw = (d % 2 == 0 ? x1 - x0 : z1 - z0) + 1 - 2 * m;
          for (int a = 1; a < fw - 1; a++)
            if (a % 3 != 0) {
              f.put(a, top + 3, 0, GLASS);
              f.put(a, top + 3, -1, WARM);
            }
        }
        cornice(x0 + m, z0 + m, x1 - m, z1 - m, top + 5, look.trim);
        return mansard(x0 + m, z0 + m, x1 - m, z1 - m, top + 6, 3, look.roof, false);
      }
      case VAULT -> {
        teeth(x0, z0, x1, z1, top + 1, QUARTZ, look.roof);
        return vault(x0 + 1, z0 + 1, x1 - 1, z1 - 1, top + 1, front, look.roof);
      }
      default -> {
        teeth(x0, z0, x1, z1, top + 1, QUARTZ, look.roof);
        box(x0 + 1, top + 1, z0 + 1, x1 - 1, top + 1, z1 - 1, SAND.full);
        int cx = (x0 + x1) / 2, cz = (z0 + z1) / 2;
        double r = w / 2.0 - 2;
        for (int k = 2; k < 7; k++)
          for (int z = (int) -r - 1; z <= r + 1; z++)
            for (int x = (int) -r - 1; x <= r + 1; x++) {
              double d = Math.hypot(x, z);
              if (d > r + 0.2) continue;
              boolean pane = Math.abs(off(degrees(x, z), 30)) < 8 && k < 6 && k > 2;
              set(cx + x, top + k, cz + z, d < r - 0.8 ? WARM : k == 6 ? look.trim.full : pane ? GLASS : look.wall);
            }
        dome(cx, cz, r, top + 7, 1, look.roof, TEAL.full, 8);
        return top + 7 + (int) r;
      }
    }
  }

  // ---------------------------------------------------------------- the channel

  /** Which part of the channel ring belongs to the palace front, in degrees either side of west. */
  static final double PALACE = 13;

  static void channel() {
    for (int z = -74; z <= 74; z++)
      for (int x = -74; x <= 74; x++) {
        double r = Math.hypot(x, z), d = r - CHANNEL_RADIUS;
        if (Math.abs(d) > 4.6) continue;
        double a = degrees(x, z), s = off(a, 11.25) * Math.PI / 180 * CHANNEL_RADIUS, g = Math.abs(s);
        double t = off(a, 2.8125) / 2.8125;
        boolean palace = Math.abs(a - 180) < PALACE;
        for (int y = 21; y < 32; y++) if (Math.abs(d) <= 4.2) set(x, y, z, AIR);
        if (Math.abs(d) <= 4.2) {
          // the mouldings that stick out
          if (Math.abs(d) > 3.5) {
            set(x, 18, z, BRONZE.full);
            set(x, 20, z, QUARTZ.full);
            if (!palace && g > 5.2) {
              boolean flag = d < 0 && Math.abs(a - 180) > 34 && Math.floorMod((int) Math.floor(a / 11.25), 2) == 0, tail = g > 6.0;
              for (int y = 5; y < 18; y++)
                set(x, y, z, flag && y > (tail ? 7 : 8) && y < 17 ? y == 16 ? GOLD : tail && y > 10 && y < 14 ? SKYBLUE : BLUE : QUARTZ.full);
            }
            continue;
          }
          boolean water = Math.abs(d) < 2.5;
          set(x, 19, z, water ? Math.abs(d) < 0.5 && Math.abs(off(a, 5.625)) < 0.45 ? SEA : Block.PRISMARINE_BRICKS : ASHLAR.full);
          set(x, 20, z, water ? WATER : QUARTZ.full);
          set(x, 21, z, water ? AIR : QUARTZ.full);
          // the bronze course has no gaps where the edge steps back
          boolean edge = false;
          for (int k = 0; k < 4; k++) edge |= Math.abs(Math.hypot(x + DX[k], z + DZ[k]) - CHANNEL_RADIUS) > 4.2;
          set(x, 18, z, edge ? BRONZE.full : ASHLAR.full);
          if (!water && Math.abs(t) < 0.27) set(x, 22, z, GREEN.low);
          if (palace) continue;
          double arch = g >= 5 ? 0 : 11 + 6.2 * Math.sqrt(1 - g * g / 25);
          for (int y = 5; y < 18; y++)
            if (y > arch) set(x, y, z, y < 6 ? QUARTZ.full : g < 5.6 && y < arch + 1.2 ? QUARTZ.full : g >= 5 ? ASHLAR.full : STONE);
        }
      }
  }

  // ---------------------------------------------------------------- planting and street furniture

  static boolean leaves(Block b) {
    return b.name().endsWith("_leaves");
  }

  /** True where a cypress has room: hardly anything but leaves within two blocks of its trunk. */
  static boolean clear(int x, int y, int z, int h) {
    int taken = 0;
    for (int k = 1; k <= h; k++)
      for (int dz = -2; dz <= 2; dz++)
        for (int dx = -2; dx <= 2; dx++) if (Math.hypot(dx, dz) < 2.1 && !empty(x + dx, y + k, z + dz) && !leaves(get(x + dx, y + k, z + dz))) taken++;
    return taken < 3;
  }

  /** A cypress. It grows round what already stands there. */
  static void cypress(int x, int y, int z, int h) {
    double w = h > 11 ? 1.9 : 1.5;
    set(x, y, z, Block.SPRUCE_LOG);
    for (int k = 1; k <= h; k++) {
      double t = (k - 1) / (double) (h - 1), r = w * Math.min(1, 0.55 + t * 3) * Math.pow(1 - t, 0.62) + 0.25;
      for (int dz = -2; dz <= 2; dz++)
        for (int dx = -2; dx <= 2; dx++)
          if (Math.hypot(dx, dz) <= r + (chance(x + dx, y + k, z + dz) - 0.5) * 0.5 && (empty(x + dx, y + k, z + dz) || leaves(get(x + dx, y + k, z + dz)))) set(x + dx, y + k, z + dz, chance(x + dx, y + k, z + dz + 7) < 0.35 ? LEAF2 : LEAVES);
      set(x, y + k, z, LEAVES);
    }
  }

  /** What stands under each second arch round the plaza, from 11.25 degrees (just south of east) onwards. */
  static final String[] SLOTS = {"trees", "workshop", "trees", "kiosk", "trees", "kiosk", "fountain", "", "", "fountain", "trees",
      "trees", "workshop", "trees", "kiosk", "trees"};

  static void model(String model, String clip, double r, double deg, double wide) {
    double a = Math.toRadians(deg), x = r * Math.cos(a), z = r * Math.sin(a);
    // it looks at the middle of the plaza
    PROPS.add(new Prop(model, clip, x, ground(x, z) + 1, z, off(deg + 90, 360), 1));
    OBSTACLES.add(new double[] {x, z, wide});
  }

  static void ringThings() {
    for (int i = 0; i < 16; i++) {
      double deg = 11.25 + i * 22.5;
      switch (SLOTS[i]) {
        case "trees" -> planter(deg, i);
        case "kiosk" -> model("kiosk", "idle", 61.2, deg, 3);
        case "fountain" -> model("fountain", "flow", 62, deg, 3.9);
        case "workshop" -> model("workshop", "work", 61.2, deg, 3);
        default -> {}
      }
    }
    // against the piers without banners: pumps, or a cypress in a tub
    for (int k = 1; k < 32; k += 2) {
      double deg = 11.25 * (k + 0.5), a = Math.toRadians(deg);
      if (Math.abs(deg - 180) < 34) continue;
      if (k == 9 || k == 29) {
        model("pump", "pump", 62, deg, 2);
        continue;
      }
      int x = (int) Math.round(61.6 * Math.cos(a)), z = (int) Math.round(61.6 * Math.sin(a));
      for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++) set(x + dx, 5, z + dz, dx == 0 && dz == 0 ? MOSS : QUARTZ.full);
      cypress(x, 6, z, 12);
      OBSTACLES.add(new double[] {x + 0.5, z + 0.5, 2.3});
    }
  }

  /** Lamps beside the avenues where they leave the plaza, but for the sector of the centre, and along the lower street. */
  static void lamps() {
    for (int i = 0; i < 8; i++)
      for (int k = -1; k <= 1; k += 2) {
        double a = Math.toRadians(i * 45), px = 59 * Math.cos(a) - k * 5.6 * Math.sin(a), pz = 59 * Math.sin(a) + k * 5.6 * Math.cos(a);
        int x = (int) Math.round(px), z = (int) Math.round(pz);
        if (Centre.sector(x, z)) continue;
        for (int y = 5; y < 10; y++) set(x, y, z, AIR); // the twigs of a cypress
        prop("lamp", "idle", x + 0.5, ground(x, z) + 1, z + 0.5, off(degrees(x, z) + 90, 360), 1.25);
        obstacle(x + 0.5, z + 0.5, 0.8);
      }
    for (int x : new int[] {86, 95, 102, 109, 115}) streetLamp(x, 18.5, NORTH);
  }

  /** A bed with a hedge round it, two cypresses and a bench. */
  static void planter(double deg, int i) {
    double a = Math.toRadians(deg);
    for (int z = -63; z <= 63; z++)
      for (int x = -63; x <= 63; x++) {
        double r = Math.hypot(x, z), s = Math.abs(off(degrees(x, z) - deg, 360)) * Math.PI / 180 * 60;
        if (r < 58.8 || r > 62.6 || s > 4.6) continue;
        boolean rim = r < 59.8 || r > 61.7 || s > 3.7;
        if (r < 59) set(x, 4, z, QUARTZ.full); // no gap over the low step
        set(x, 5, z, rim ? QUARTZ.full : MOSS);
        if (!rim) set(x, 6, z, chance(x, 9, z) < 0.4 ? BLOOM : HEDGE);
      }
    for (int k = -1; k <= 1; k += 2) {
      double b = a + k * 2.3 / 60;
      cypress((int) Math.round(60.6 * Math.cos(b)), 5, (int) Math.round(60.6 * Math.sin(b)), 13 + (i * 7 + k) % 3);
    }
    OBSTACLES.add(new double[] {60.6 * Math.cos(a), 60.6 * Math.sin(a), 5.2});
    // a bench in front of it, looking at the plaza
    int bx = (int) Math.round(56.4 * Math.cos(a)), bz = (int) Math.round(56.4 * Math.sin(a));
    int back = Math.abs(bx) > Math.abs(bz) ? bx > 0 ? EAST : WEST : bz > 0 ? SOUTH : NORTH, along = back + 1 & 3;
    for (int k = -1; k <= 1; k++) set(bx + DX[along] * k, 4, bz + DZ[along] * k, Block.PALE_OAK_STAIRS.withProperty("facing", DIR[back]));
    OBSTACLES.add(new double[] {bx + 0.5, bz + 0.5, 1.8});
  }

  // ---------------------------------------------------------------- districts

  /** Turns a place in a district (u away from the plaza, v along the street) into the world. */
  record Sector(int out, int side) {
    int x(int u, int v) {
      return DX[out] * u + DX[side] * v;
    }

    int z(int u, int v) {
      return DZ[out] * u + DZ[side] * v;
    }

    int house(int u0, int v0, int u1, int v1, int floors, int bay, int roof, Look look) {
      int xa = x(u0, v0), xb = x(u1, v1), za = z(u0, v0), zb = z(u1, v1);
      return City.house(Math.min(xa, xb), Math.min(za, zb), Math.max(xa, xb), Math.max(za, zb), 5, floors, bay, opposite(out), roof, look);
    }

    void tower(int u, int v, double r, int top, int flutes, int crown, Look look) {
      City.tower(x(u, v), z(u, v), r, 5, top, flutes, crown, look);
    }
  }

  static void districts() {
    Look cream = new Look(), stone = new Look().wall(ASHLAR.full, STONE), warm = new Look().wall(ROSE, STONE);
    Look olive = new Look().roof(OLIVE), teal = new Look().roof(TEAL).wall(CALCITE.full, STONE);
    int[][] sides = {{EAST, NORTH}, {EAST, SOUTH}, {NORTH, EAST}, {SOUTH, EAST}, {NORTH, WEST}, {SOUTH, WEST}};
    for (int i = 0; i < 6; i++) {
      Sector s = new Sector(sides[i][0], sides[i][1]);
      int up = i / 2; // 0 in the east, 2 next to the palace
      Look a = i % 2 == 0 ? cream : warm, b = i % 2 == 0 ? stone : cream, c = i % 3 == 0 ? olive : teal;
      if (i < 2) {
        // the eastern houses make room for Lantern Street
        s.house(70, 24, 84, 37, 3, 5, i % 2 == 0 ? MANSARD : HALLDOME, b);
        s.house(64, 40, 76, 50, 2, 5, i % 2 == 0 ? TEETH : VAULT, c);
        s.house(80, 48, 90, 58, 2, 5, MANSARD, b);
        if (i == 1) s.tower(75, 24, 4.6, 27, 8, DOME, stone);
        s.tower(67, 39, 4.6, 21, 8, DOME, cream);
        continue;
      }
      s.house(73, 9, 86, 21, 3 + up, 4, i % 2 == 0 ? VAULT : MANSARD, a);
      s.house(70, 24, 84, 37, 3 + up, 5, i % 2 == 0 ? MANSARD : HALLDOME, b);
      s.house(64, 40, 76, 50, 2 + up, 5, i % 2 == 0 ? TEETH : VAULT, c);
      s.house(90, 10, 102, 25, 2 + up, 5, MANSARD, c);
      s.house(88, 29, 101, 43, 3 + up, 5, i % 2 == 0 ? HALLDOME : TEETH, a);
      s.house(80, 48, 90, 58, 2 + up, 5, MANSARD, b);
      int front = opposite(s.out), roofY = 5 + (3 + up) * 6;
      pipe(s.x(80, 7), s.z(80, 7), opposite(s.side), 5, roofY + 4);
      pipe(s.x(96, 8), s.z(96, 8), opposite(s.side), 5, roofY - 3);
      pipe(s.x(76, 52), s.z(76, 52), s.side, 5, roofY - 3);
      if (i % 2 == 0) cog(s.x(73, 15) + 0.5 + DX[front] * 2, roofY + 2.6, s.z(73, 15) + 0.5 + DZ[front] * 2, front, 1.15f, false);
      else {
        // two gears in a panel over the middle house
        int y0 = roofY - 9;
        for (int v = 27; v <= 34; v++) for (int y = y0; y < y0 + 8; y++) set(s.x(69, v), y, s.z(69, v), v == 27 || v == 34 || y == y0 || y == y0 + 7 ? QUARTZ.full : TEAL.full);
        double gx = s.x(68, 0) + 0.5 - DX[front] * 0.1, gz = s.z(68, 0) + 0.5 - DZ[front] * 0.1;
        cog(gx + DX[s.side] * 29.4, y0 + 3.6, gz + DZ[s.side] * 29.4, front, 0.95f, false);
        cog(gx + DX[s.side] * 32.9, y0 + 5.6, gz + DZ[s.side] * 32.9, front, 0.6f, true);
      }
      s.tower(75, 23, 4.6, roofY + 10, 8, i % 2 == 0 ? CONE : DOME, stone);
      s.tower(67, 39, 4.6, up == 0 ? 21 : 22 + up * 6, 8, up == 0 ? DOME : SPIRE, cream);
      s.tower(92, 27, 5.6, 32 + up * 10, 8, up == 0 || i % 2 == 0 ? GEARTOP : SPIRE, stone);
    }
  }

  /** Lawns, hedges and cypresses behind the houses and along the quay. */
  static void gardens() {
    boolean[][] lawn = new boolean[220][220];
    for (int z = -108; z <= 108; z++)
      for (int x = -108; x <= 108; x++) {
        double r = Math.hypot(x, z), lane = lane(x, z);
        if (r < 76 || r > 106.6 || !empty(x, 5, z) || empty(x, 4, z) || x > 70 && Math.abs(z) < 47 || Math.abs(degrees(x, z) - 180) < 40 && r < 88) continue;
        boolean bed = r > 103.6 || lane > 7;
        if (!bed || lane < 6 || r > 101.4 && r <= 103.6) continue;
        boolean open = true;
        for (int d = 0; d < 4; d++) for (int k = 1; k <= 2; k++) open &= empty(x + DX[d] * k, 5, z + DZ[d] * k);
        lawn[x + 110][z + 110] = open;
      }
    tidy(lawn);
    for (int z = -108; z <= 108; z++)
      for (int x = -108; x <= 108; x++) {
        if (!lawn[x + 110][z + 110]) continue;
        double r = Math.hypot(x, z), lane = lane(x, z);
        set(x, 4, z, GRASS);
        if (r > 103.6 && r < 104.6 || lane < 7) set(x, 5, z, HEDGE);
        else if (chance(x, 3, z) < 0.06) set(x, 5, z, BLOOM);
      }
    // cypresses along the quay, a little to one side where a house is in the way
    for (int i = 0; i < 72; i++)
      for (double[] aside : new double[][] {{0, 0}, {0, 1}, {1, 0}, {-1, 0}, {2, 0}, {-2, 0}, {2, 1}, {-2, 1}}) {
        double deg = i * 5 + 2.5 + aside[0], a = Math.toRadians(deg), r = 105.6 + aside[1];
        int x = (int) Math.round(r * Math.cos(a)), z = (int) Math.round(r * Math.sin(a)), h = 11 + i % 4;
        if (lane(x, z) <= 11 || Math.abs(deg - 180) <= 24 || x >= 70 && Math.abs(z) <= 47) continue;
        if (empty(x, 4, z) || get(x, 4, z).equals(WATER) || !clear(x, 5, z, h)) continue;
        cypress(x, 5, z, h);
        break;
      }
  }

  /** Takes narrow strips and small patches off a lawn. */
  private static void tidy(boolean[][] lawn) {
    int n = lawn.length;
    boolean[][] wide = new boolean[n][n];
    for (int i = 0; i < n - 1; i++)
      for (int k = 0; k < n - 1; k++)
        if (lawn[i][k] && lawn[i + 1][k] && lawn[i][k + 1] && lawn[i + 1][k + 1]) wide[i][k] = wide[i + 1][k] = wide[i][k + 1] = wide[i + 1][k + 1] = true;
    for (int i = 0; i < n; i++) System.arraycopy(wide[i], 0, lawn[i], 0, n);
    for (int i = 0; i < n; i++)
      for (int k = 0; k < n; k++) {
        if (!wide[i][k]) continue;
        List<int[]> patch = new ArrayList<>(List.of(new int[] {i, k}));
        wide[i][k] = false;
        for (int next = 0; next < patch.size(); next++)
          for (int d = 0; d < 4; d++) {
            int a = patch.get(next)[0] + DX[d], b = patch.get(next)[1] + DZ[d];
            if (a < 0 || b < 0 || a >= n || b >= n || !wide[a][b]) continue;
            wide[a][b] = false;
            patch.add(new int[] {a, b});
          }
        if (patch.size() < 16) for (int[] at : patch) lawn[at[0]][at[1]] = false;
      }
  }

  // ---------------------------------------------------------------- the palace

  static void palace() {
    Look royal = new Look();
    royal.lit = 0.8;
    // wings and main hall, stepping back towards the axis like the channel in front of them
    for (int k = -1; k <= 1; k += 2) {
      int z0 = k * 25, z1 = k * 45;
      house(-94, Math.min(z0, z1), -72, Math.max(z0, z1), 5, 4, 5, EAST, MANSARD, royal);
      house(-92, Math.min(k * 46, k * 57), -80, Math.max(k * 46, k * 57), 5, 4, 5, EAST, TEETH, royal);
    }
    house(-100, -25, -73, 25, 5, 5, 5, EAST, MANSARD, royal);
    for (int k = -1; k <= 1; k += 2) {
      tower(-77, k * 25, 5.6, 5, 40, 8, PIPES, royal);
      tower(-74, k * 40, 7.6, 5, 38, 12, GLASSDOME, royal);
    }
    for (int k = -1; k <= 1; k += 2) {
      box(-72, 30, k * 24, -72, 36, k * 26, AIR); // the front flute of the tower, above the eaves of the wing
      for (int y = 10; y < 30; y += 6) set(-72, y, k * 24, QUARTZ.full);
    }
    clockTower(royal);
    portal();
    ring();
    gates();
  }

  static void clockTower(Look look) {
    tower(-85, 0, 11.4, 5, 64, 20, PIPES, look);
    // the flat front with three tall windows, and the clock in a round head above them
    box(-80, 5, -8, -73, 63, 8, look.wall);
    Face f = new Face(-73, 8, EAST);
    int cy = 53;
    for (int a = -1; a < 18; a++)
      for (int y = 23; y <= 64; y++) {
        int c = Math.abs(a - 8);
        double q = Math.hypot(c, y - cy);
        if (y > cy && q > 9.4) {
          if (c <= 8) for (int d = 0; d > -4; d--) f.put(a, y, d, AIR);
        } else if (y > 42 && q < 7) f.put(a, y, 0, DARK);
        else if (y > 42 && q < 9.4) f.put(a, y, 1, q < 8 ? GOLD : QUARTZ.full);
        else if (c == 8 || c == 3) f.put(a, y, 1, QPILLAR);
        else if (y > 24 && y < 41 && c < 8) {
          int m = c < 3 ? c : Math.abs(c - 5) == 2 ? 2 : Math.abs(c - 5);
          if (c > 3 && c == 7 || y == 40 && m > 0 || y == 39 && m == 2) continue;
          f.put(a, y, 0, AIR);
          f.put(a, y, -1, m == 0 ? y == 32 ? GOLD : PALEGLASS : y % 8 == 0 ? VERDIGRIS : GLASS);
          f.put(a, y, -2, y % 3 == 1 ? WARM : ROSE);
        }
      }
    for (int a = -1; a < 18; a++) {
      f.put(a, 23, 1, QUARTZ.full);
      f.put(a, 41, 1, QUARTZ.under[WEST]);
      f.put(a, 42, 1, BRONZE.full);
    }
    PROPS.add(new Prop("clock", "turn", -71.6, cy + 0.5, 0.5, YAW[EAST], 1.75f));
    cog(-66.6, 12.6, 0.5, EAST, 1.05f, false); // over the great door
    // two gears that drive it, on brackets
    for (int k = -1; k <= 1; k += 2) {
      box(-79, cy - 7, k * 9, -75, cy - 5, k * 13, BRONZE.full);
      box(-80, cy - 9, k * 9, -76, cy - 8, k * 12, QUARTZ.full);
      cog(-73.6, cy - 5.5, 0.5 + k * 13.4, EAST, 1.55f, k > 0);
    }
  }

  static void cog(double x, double y, double z, int front, float scale, boolean back) {
    PROPS.add(new Prop("cog", back ? "turn_back" : "turn", x, y, z, YAW[front], scale));
  }

  static void portal() {
    // the pavilion that carries the channel over the great door
    for (int z = -16; z <= 16; z++)
      for (int x = -74; x <= -61; x++) {
        double r = Math.hypot(x, z);
        int zz = Math.abs(z);
        int front = zz <= 10 ? -62 : -64;
        if (x < front) box(x, 5, z, x, 18, z, ASHLAR.full);
      }
    Face f = new Face(-63, 10, EAST);
    for (int a = 0; a <= 20; a++)
      for (int y = 5; y <= 18; y++) {
        double q = Math.hypot(a - 10, Math.max(0, y - 10)), side = Math.abs(a - 10);
        double e = y <= 10 ? side : q;
        if (e < 6.5) {
          for (int d = 0; d > -5; d--) f.put(a, y, d, AIR);
          boolean door = side <= 2 && y <= 10;
          f.put(a, y, -5, door ? side == 0 ? GOLD : VERDIGRIS : (int) side % 3 == 0 || y == 11 ? GREEN.full : GLASS);
          f.put(a, y, -6, y % 3 == 1 ? WARM : ROSE);
        } else if (e < 7.5) f.put(a, y, 1, GOLD);
        else if (e < 8.7) f.put(a, y, 1, QUARTZ.full);
        else if (e < 10.6 && y > 9 && Math.abs(off(Math.toDegrees(Math.atan2(y - 10, a - 10)), 22.5)) < 6.5) f.put(a, y, 1, BRONZE.full);
        else f.put(a, y, 0, STONE);
      }
  }

  /** Copper pipes that climb a wall and bend onto the roof. */
  static void pipe(int x, int z, int out, int y0, int y1) {
    for (int k = 0; k <= 2; k += 2) {
      int px = x + DX[out + 1 & 3] * k, pz = z + DZ[out + 1 & 3] * k, top = y1 + k;
      for (int y = y0; y <= top; y++) set(px, y, pz, (y + k) % 7 == 3 ? BRONZE.full : TUBE);
      for (int d = 0; d <= 3; d++) set(px - DX[out] * d, top, pz - DZ[out] * d, d == 3 ? BRONZE.full : TUBE);
      for (int y = top - 2; y < top; y++) set(px - DX[out] * 3, y, pz - DZ[out] * 3, TUBE);
    }
  }

  /** Gears beside the great door, and the two falls that run from the channel into basins beside the palace steps. */
  static void falls() {
    for (int k = -1; k <= 1; k += 2) {
      for (int z = 11; z <= 16; z++)
        for (int y = 6; y <= 17; y++) {
          boolean frame = z == 11 || z == 16 || y == 6 || y == 17;
          set(-65, y, k * z, frame ? QUARTZ.full : TEAL.full);
          if (frame) set(-64, y, k * z, y == 17 ? QUARTZ.high : y == 6 ? QUARTZ.full : QPILLAR);
        }
      cog(-63.9, 9.8, 0.5 + k * 13.5, EAST, 0.85f, k > 0);
      cog(-63.9, 14.2, 0.5 + k * 13.5, EAST, 0.75f, k < 0);
    }
    for (int z = -40; z <= 40; z++)
      for (int x = -72; x <= -50; x++) {
        double r = Math.hypot(x, z), g = Math.abs(Math.abs(degrees(x, z) - 180) - 22.5) * Math.PI / 180 * r;
        if (g > 6 || r < 58 || r > 70.6) continue;
        boolean lip = g < 5.6 || r < 66;
        if (!lip) continue;
        boolean pool = g < 4.4 && r > 59.2 && r < 67;
        if (r < 66 || pool) {
          set(x, 4, z, pool ? Block.PRISMARINE_BRICKS : STONE);
          set(x, 5, z, pool ? WATER : QUARTZ.full);
          if (pool && chance(x, 5, z) < 0.04) set(x, 4, z, SEA);
          if (!pool && r < 59 && g > 4.6) {
            set(x, 6, z, GREEN.full);
            set(x, 7, z, LANTERN);
          }
        }
        if (g < 5 && r >= 67 && r < 69.6) for (int y = 5; y < 18; y++) if (empty(x, y, z)) set(x, y, z, r < 68 ? FALL : r < 69 ? y == 5 || y == 17 ? SEA : QUARTZ.full : ASHLAR.full);
      }
    for (int k = -1; k <= 1; k += 2) for (double r = 59; r <= 65; r += 3) OBSTACLES.add(new double[] {-r * Math.cos(Math.PI / 8), k * r * Math.sin(Math.PI / 8), 6.6});
  }

  /** The stone ring that holds the great gear. Its legs stand in the lake. */
  static void ring() {
    int cy = 62;
    for (int z = -37; z <= 37; z++)
      for (int x = -115; x <= -103; x++) {
        int c = Math.abs(z);
        if (c <= 3 ? x > -111 : c < 31 || x < -112) continue;
        for (int y = BOTTOM + 1; y < 5; y++) if (empty(x, y, z) || get(x, y, z).equals(WATER)) set(x, y, z, y == 4 ? QUARTZ.full : ASHLAR.full);
      }
    for (int y = 5; y < TOP; y++)
      for (int z = -42; z <= 42; z++) {
        double q = Math.hypot(z, y - cy), a = degrees(z, y - cy);
        double tooth = gearEdge(36.5, a / 15, 1.6);
        if (q > 32.2 && q < tooth)
          for (int x = -110; x <= -105; x++)
            set(x, y, z, q < 33.3 ? GOLD : q > tooth - 1.1 ? GREEN.full : x == -110 || x == -105 ? QUARTZ.full : ASHLAR.full);
        int leg = Math.abs(Math.abs(z) - 34);
        if (leg <= 3 && y <= cy - 6 && q >= 32.2) {
          boolean band = (cy - y) % 12 == 6 || y == 5;
          box(-112, y, z, -103, y, z, band ? QUARTZ.full : leg == 3 ? QPILLAR : STONE);
          for (int x : new int[] {-112, -103}) if (!band && leg <= 1) set(x, y, z, leg == 0 ? VERDIGRIS : TEAL.full);
        }
        if (Math.abs(z) <= 3 && y <= cy + 3 || Math.abs(y - cy) <= 2 && q < 33) box(-115, y, z, -111, y, z, Math.abs(z) == 3 || Math.abs(y - cy) == 2 ? BRONZE.full : ASHLAR.full);
      }
    PROPS.add(new Prop("greatcog", "turn", -106.5, cy + 0.5, 0.5, YAW[EAST], 6f));
  }

  /** The outer gates on the cardinal avenues, each with a gear or a clock in a ring over the road. */
  static void gates() {
    int[] dirs = {NORTH, SOUTH};
    for (int out : dirs) {
      Sector s = new Sector(out, out + 1 & 3);
      boolean low = out == EAST;
      int top = low ? 18 : 29, cy = low ? 26 : 40, big = low ? 6 : 9;
      for (int v = -9; v <= 9; v++)
        for (int u = 97; u <= 101; u++) {
          int c = Math.abs(v);
          for (int y = 5; y <= top; y++) {
            boolean pylon = c >= 6, skin = u == 97 || u == 101;
            double arch = c >= 6 ? 0 : top - 8 + 4.5 * Math.sqrt(1 - c * c / 36.0);
            if (y <= arch) continue;
            boolean slot = pylon && c >= 7 && c <= 8 && y > 9 && y < top - 4;
            if (skin && slot) set(s.x(u, v), y, s.z(u, v), AIR);
            else set(s.x(u, v), y, s.z(u, v), slot ? (u == 98 || u == 100 ? GLASS : WARM) : y == top || y == top - 3 ? QUARTZ.full : pylon ? STONE : ASHLAR.full);
          }
          if (c >= 6 && u > 97 && u < 101) set(s.x(u, v), top + 1, s.z(u, v), QUARTZ.full);
        }
      for (int v = -big - 3; v <= big + 3; v++)
        for (int y = top; y <= cy + big + 3; y++) {
          double q = Math.hypot(v, y - cy), edge = gearEdge(big + 0.6, degrees(v, y - cy) / (low ? 30 : 22.5), 1.1);
          if (q >= edge || q < big - 1.6) continue;
          for (int u = 98; u <= 100; u++) set(s.x(u, v), y, s.z(u, v), q > edge - 1.05 ? GREEN.full : q < big - 0.6 ? GOLD : QUARTZ.full);
        }
      if (!low) {
        box(s.x(98, 0), top + 1, s.z(98, 0), s.x(100, 0), cy, s.z(100, 0), BRONZE.full);
        cog(s.x(97, 0) + 0.5 - DX[out] * 0.8, cy + 0.5, s.z(97, 0) + 0.5 - DZ[out] * 0.8, opposite(out), 2.4f, out == NORTH);
      } else {
        for (int v = -5; v <= 5; v++) for (int y = cy - 5; y <= cy + 5; y++) if (Math.hypot(v, y - cy) < 4.8) set(s.x(99, v), y, s.z(99, v), DARK);
        PROPS.add(new Prop("clock", "turn", s.x(98, 0) + 0.2, cy + 0.5, s.z(98, 0) + 0.5, YAW[WEST], 1.1f));
      }
    }
    // obelisks where the diagonal avenues reach the water
    for (int i = 1; i < 8; i += 2)
      for (int k = -1; k <= 1; k += 2) {
        double a = Math.toRadians(i * 45);
        obelisk((int) Math.round(105 * Math.cos(a) - k * 8 * Math.sin(a)), (int) Math.round(105 * Math.sin(a) + k * 8 * Math.cos(a)), 5, 20);
      }
  }

  static void obelisk(int x, int z, int y, int h) {
    box(x - 2, y, z - 2, x + 2, y + 1, z + 2, QUARTZ.full);
    box(x - 1, y + 2, z - 1, x + 1, y + h, z + 1, STONE);
    for (int d = 0; d < 4; d++) {
      box(x + DX[d] * 2, y + 2, z + DZ[d] * 2, x + DX[d] * 2, y + h - 4, z + DZ[d] * 2, QPILLAR);
      set(x + DX[d] * 2, y + h - 3, z + DZ[d] * 2, QUARTZ.step[opposite(d)]);
    }
    box(x - 1, y + h - 2, z - 1, x + 1, y + h - 1, z + 1, WARM);
    for (int d = 0; d < 4; d++) box(x + DX[d], y + h - 2, z + DZ[d], x + DX[d], y + h - 1, z + DZ[d], GLASS);
    for (int e = 0; e < 4; e++) box(x + (e % 2 * 2 - 1), y + h - 2, z + (e / 2 * 2 - 1), x + (e % 2 * 2 - 1), y + h - 1, z + (e / 2 * 2 - 1), GREEN.full);
    box(x - 1, y + h, z - 1, x + 1, y + h, z + 1, GREEN.full);
    for (int d = 0; d < 4; d++) set(x + DX[d], y + h + 1, z + DZ[d], GREEN.step[opposite(d)]);
    set(x, y + h + 1, z, GREEN.full);
    set(x, y + h + 2, z, GOLD);
    set(x, y + h + 3, z, ROD);
  }

  // ---------------------------------------------------------------- Lantern Street

  /*
   * The eastern quarter, in layers. From north to south, v being the distance from the middle line of the bend:
   *   v -35..-32  a tall wall with arches and banners      v -31..-21  a garden terrace, floor 14
   *   v -20..-10  shops                                    v  -9..5    Lantern Street, floor 4
   *   v   7..9    a bright water channel at its edge       v  11..18   the lower street, floor -2
   *   v  19..30   small shops by the water, then a harbour basin
   * Stairs join the lower street to the upper one at both ends, and a long bridge leads on over the lake.
   */
  static final int QUARTER = 73, STREET_END = 128, BRIDGE = 132, BRIDGE_END = 172, FAR = 178, LOW = -2, HIGH = 14;

  /** How far the street has bent to the south at x. */
  static int bend(int x) {
    return (int) Math.round(smooth(x));
  }

  static double smooth(double x) {
    double t = Math.clamp((x - 84) / 40, 0, 1);
    return 12 * t * t * (3 - 2 * t);
  }

  /** The height of the bridge's walk. */
  static double deck(int x) {
    return x <= 130 || x >= BRIDGE_END + 2 ? 4 : 4 + Math.round(7 * Math.sin(Math.PI * (x - 130) / (BRIDGE_END + 2 - 130))) / 2.0;
  }

  /** The floor of the eastern quarter, NaN where it has none. Halves are slabs. */
  static double quarter(int x, int z) {
    if (x < QUARTER || x > FAR + 8) return Double.NaN;
    int v = z - bend(x);
    if (x >= BRIDGE) return Math.abs(v) <= (x > BRIDGE_END ? 9 : 6) ? deck(x) : Double.NaN;
    if (v < -35) return Double.NaN;
    int stair = z - bend(112);
    if (x >= 110 && x <= 114 && stair <= -10 && stair >= -30) return 4 + (-10 - stair) * 0.5;
    if (v <= -21) return x >= 88 ? HIGH : Double.NaN;
    if (v <= 10) return 4;
    if (v <= 18 && x >= 74 && x <= 86) return 4 - (x - 74) * 0.5;
    if (x < 86) return Double.NaN;
    if (v > 18 && (Math.hypot(x - 127, v - 28) <= 4.3 || v < 26 && x >= 128 && x <= 130)) return 4; // the lookout
    if (x >= 116) return v > 18 ? Double.NaN : Math.min(4, LOW + (x - 116) * 0.5);
    return v <= 30 ? LOW : Double.NaN;
  }

  static boolean harbour(int x, int z) {
    return x >= 86 && x < BRIDGE && z > 0 && z < 46 && Double.isNaN(quarter(x, z));
  }

  /** The floor anywhere in the east, NaN over water. */
  static double floor(int x, int z) {
    double q = quarter(x, z), r = Math.hypot(x, z);
    if (!Double.isNaN(q)) return q;
    return r > ISLAND || harbour(x, z) ? Double.NaN : r < 62 ? step(r) : 4;
  }

  static void lanternStreet() {
    quarterGround();
    waterEdge();
    longWall();
    shops();
    lowerShops();
    footbridge(96, 24, 5);
    lookout();
    longBridge();
    streetLights();
  }

  static Block streetPaving(int x, int v) {
    if (v <= -21) return v >= -24 ? STONE : GRASS;
    if (v <= 10) {
      if (v == -9 || v == 5) return QUARTZ.full;
      if (v < -9 || v > 5) return ROSE;
      // a pale gear in the paving now and then
      int k = Math.floorMod(x - 80, 16) - 8;
      double q = Math.hypot(k, v + 2);
      if (x > 74 && q < gearEdge(4.6, degrees(k, v + 2) / 36, 0.9)) return q > 2.8 || q < 1.2 ? ROSE : QUARTZ.full;
      return STONE;
    }
    return v == 11 || v == 18 ? QUARTZ.full : v > 18 ? STONE : ROSE;
  }

  static void quarterGround() {
    for (int x = QUARTER; x < BRIDGE; x++)
      for (int z = -50; z <= 50; z++) {
        double l = quarter(x, z);
        if (Double.isNaN(l)) {
          if (harbour(x, z)) for (int y = BOTTOM; y < 45; y++) set(x, y, z, y == BOTTOM ? Block.SAND : y <= LAKE ? WATER : AIR);
          continue;
        }
        int v = z - bend(x), top = (int) Math.floor(l);
        for (int y = top + 1; y < 45; y++) set(x, y, z, AIR);
        for (int y = BOTTOM; y < top; y++) set(x, y, z, y <= LAKE ? Block.STONE_BRICKS : ASHLAR.full);
        boolean stairs = x >= 110 && x <= 114 && z - bend(112) <= -10 && z - bend(112) >= -30 || v > 10 && v <= 18 && (x < 86 || x >= 116);
        set(x, top, z, stairs ? QUARTZ.full : streetPaving(x, v));
        if (l > top) set(x, top + 1, z, QUARTZ.low);
      }
    // balustrades wherever the ground falls away
    for (int x = QUARTER + 1; x < BRIDGE; x++)
      for (int z = -40; z <= 48; z++) {
        double l = floor(x, z);
        if (Double.isNaN(l)) continue;
        boolean edge = false;
        for (int d = 0; d < 4; d++) {
          double o = floor(x + DX[d], z + DZ[d]);
          edge |= Double.isNaN(o) || o < l - 0.9;
        }
        if (edge && l == 4) set(x, 4, z, QUARTZ.full); // the paving would show in the quay wall
        if (edge && z - bend(x) > -30 && empty(x, (int) Math.ceil(l) + 1, z)) balustrade(x, z, l, z > 0 && Math.floorMod(x, 8) == 4);
      }
  }

  static void balustrade(int x, int z, double l, boolean post) {
    int y = (int) Math.ceil(l) + 1;
    set(x, y, z, post ? QUARTZ.full : WALL);
    set(x, y + 1, z, post ? QUARTZ.full : QUARTZ.low);
    if (post) set(x, y + 2, z, GREEN.low);
  }

  /** A piece of an open stone railing on the ground at 4: a box of flowers, the pedestal of a lamp, or what is between them. */
  static void railing(int x, int z, boolean flowers, boolean tall, boolean pedestal) {
    set(x, 5, z, flowers || pedestal ? QUARTZ.full : WALL);
    set(x, 6, z, flowers ? MOSS : pedestal ? QUARTZ.full : QUARTZ.low);
    if (flowers) set(x, 7, z, tall ? Block.LILAC.withProperty("half", "lower") : Block.ALLIUM);
    if (flowers && tall) set(x, 8, z, Block.LILAC.withProperty("half", "upper"));
  }

  /** The bright channel along the edge of the street, its planters, and the arched wall below it. */
  static void waterEdge() {
    for (int x = 77; x <= 127; x++)
      for (int v = 6; v <= 10; v++) {
        int z = v + bend(x);
        if (v == 6 || v == 10 || x == 77 || x == 127) {
          set(x, 4, z, QUARTZ.full);
          if (v != 6 || x == 77 || x == 127) continue;
          int k = Math.floorMod(x, 10);
          railing(x, z, k > 0 && k < 4, k == 2, k == 7);
        } else {
          set(x, 4, z, WATER);
          set(x, 3, z, v == 8 && x % 4 == 0 ? SEA : AQUA.full);
        }
      }
    for (int x = 87; x < 116; x++) {
      int k = (x - 87) % 7, z = 10 + bend(x);
      if (k == 0) for (int y = LOW + 1; y <= 3; y++) set(x, y, z + 1, y == 3 ? QUARTZ.under[NORTH] : QPILLAR);
      else if (k >= 2 && k <= 5)
        vaultShop(x, z, k, (x - 87) / 7);
    }
  }

  /** One column of the little shops in the arches under the street: paint, a door, lit windows and a striped awning. */
  static void vaultShop(int x, int z, int k, int shop) {
    Mat paint = shop % 2 == 0 ? PINK : INK, stripe = shop % 3 == 0 ? CORAL : shop % 3 == 1 ? AQUA : PINK, m = k % 2 == 0 ? stripe : QUARTZ;
    int y = LOW + 1;
    boolean stall = shop == 1, door = k == (shop % 2 == 0 || stall ? 2 : 5); // one has a stall before its window
    for (int e = 0; e < 3; e++) {
      set(x, y + e, z, e == 0 || door ? paint.full : Block.GLASS);
      set(x, y + e, z - 1, e == 2 ? WARM : e == 1 && k % 2 == 0 ? Block.BOOKSHELF : ROSE);
    }
    if (door) for (int e = 0; e < 2; e++) set(x, y + e, z, Block.WARPED_DOOR.withProperty("facing", DIR[SOUTH]).withProperty("half", e == 0 ? "lower" : "upper"));
    set(x, y + 3, z, paint.full);
    if (!stall) set(x, y + 3, z + 1, m.step[NORTH]);
  }

  /** The tall wall behind the garden terrace, with blind arches, banners and a toothed top. */
  static void longWall() {
    int top = 29;
    for (int x = 88; x <= 131; x++) {
      int z = bend(x) - 32, k = Math.floorMod(x - 88, 8), m = Math.min(k, 8 - k);
      boolean flag = Math.floorMod(x - 88, 16) < 8;
      for (int d = 0; d < 4; d++) for (int y = LAKE; y <= top; y++) set(x, y, z - d, d == 3 ? ASHLAR.full : STONE);
      for (int y = HIGH + 1; y <= top; y++) {
        if (m == 0) set(x, y, z + 1, y == HIGH + 1 || y == top ? QUARTZ.full : QPILLAR);
        else if (y > HIGH + 1 && y < 24 + Math.min(m, 3)) {
          boolean pane = !flag && m > 1 && y > HIGH + 4;
          set(x, y, z, AIR);
          set(x, y, z - 1, pane ? y % 5 == 0 ? VERDIGRIS : GLASS : ROSE);
          if (pane) set(x, y, z - 2, y % 3 == 0 ? WARM : ROSE);
        }
        if (flag && m >= 3 && y > (m == 4 ? 16 : 17) && y < 26) set(x, y, z, y == 25 ? GOLD : m == 4 && y > 19 && y < 23 ? SKYBLUE : BLUE);
      }
      set(x, top + 1, z + 1, QUARTZ.under[NORTH]);
      for (int d = 0; d < 4; d++) set(x, top + 1, z - d, QUARTZ.full);
      if (k % 4 < 2) {
        set(x, top + 2, z, QUARTZ.full);
        set(x, top + 3, z, GREEN.low);
      }
      // the garden in front of it
      for (int v = -31; v <= -25; v++) {
        int gz = bend(x) + v;
        if (v > -31 && !empty(x, HIGH + 1, gz)) continue; // the balustrade at its ends
        if (x >= 109 && x <= 115) {
          if (v == -31) set(x, HIGH, gz, CALCITE.full);
        } else if (v == -25) set(x, HIGH + 1, gz, HEDGE);
        else if (chance(x, 21, gz) < 0.12) set(x, HIGH + 1, gz, chance(x, 22, gz) < 0.5 ? BLOOM : Block.ALLIUM);
      }
    }
    for (int x : new int[] {88, 131}) tower(x, bend(x) - 34, 4.6, LAKE, 26, 8, CONE, new Look());
    // not before the two arches with a gear, nor on the stair
    for (int x = 90; x <= 130; x += 4) {
      boolean tall = x % 8 == 2;
      int z = bend(x) - (tall ? 28 : 29), h = tall ? 13 : 10;
      if ((x < 98 || x > 117 || x == 106) && clear(x, HIGH + 1, z, h)) cypress(x, HIGH + 1, z, h);
    }
  }

  static final Mat PINK = new Mat("cherry_planks", "cherry"), CORAL = new Mat("cinnabar_bricks", "cinnabar_brick");
  static final Mat AQUA = new Mat("prismarine_bricks", "prismarine_brick"), INK = new Mat("warped_planks", "warped");

  /** What one shop looks like. */
  record Shop(int storeys, Block wall, Mat paint, Mat stripe, int roof, Mat tiles, int door, Block goods) {}

  static final int BARREL = 10, ROUND = 11, STEEP = 12, FLAT = 13;

  /** A shop with a painted front, a lit window full of goods, a striped awning and rooms above. */
  static void shop(int x0, int x1, int front, int deep, int y0, int out, Shop s) {
    int z0 = out == SOUTH ? front - deep + 1 : front, z1 = out == SOUTH ? front : front + deep - 1, w = x1 - x0 + 1, in = opposite(out);
    Face f = face(x0, z0, x1, z1, out);
    int top = y0 + (s.storeys == 1 ? 5 : 11);
    box(x0, y0, z0, x1, top - 1, z1, s.wall);
    for (int d = 0; d < 4; d++) {
      Face g = face(x0, z0, x1, z1, d);
      int gw = d % 2 == 0 ? w : deep;
      for (int a : new int[] {0, gw - 1}) for (int y = y0; y < top; y++) g.put(a, y, 1, y == y0 || y == top - 1 ? QUARTZ.full : QPILLAR);
      if (d != out) for (int k = 0; k < s.storeys; k++) for (int a = 2; a + 2 < gw - 1; a += 4) window(g, a, 2, y0 + 1 + k * 6, 3, new Look(), false);
    }
    for (int a = 1; a < w - 1; a++) {
      f.put(a, y0 + 3, 0, s.paint.full);
      f.put(a, y0 + 4, 0, QUARTZ.full);
      if (a == s.door) {
        for (int k = 0; k < 2; k++) {
          f.put(a, y0 + k, 0, Block.WARPED_DOOR.withProperty("facing", DIR[out]).withProperty("half", k == 0 ? "lower" : "upper"));
          f.put(a, y0 + k, -1, s.paint.full);
        }
        f.put(a, y0 + 2, 0, GLASS);
        f.put(a, y0 + 2, -1, WARM);
      } else {
        boolean post = Math.abs(a - s.door) == 1;
        f.put(a, y0, 0, s.paint.full);
        for (int k = 1; k < 3; k++) {
          f.put(a, y0 + k, 0, post ? s.paint.full : Block.GLASS);
          f.put(a, y0 + k, -1, post || k == 2 ? AIR : a % 2 == 0 ? s.goods : Block.POTTED_PINK_TULIP);
          f.put(a, y0 + k, -2, k == 2 ? WARM : Block.BOOKSHELF);
        }
      }
      Mat m = a % 2 == 0 ? s.stripe : QUARTZ;
      f.put(a, y0 + 4, 1, m.step[in]);
      f.put(a, y0 + 3, 2, m.high);
    }
    if (s.storeys > 1) {
      int c = w / 2;
      for (int a = 1; a < w - 1; a++) f.put(a, y0 + 5, 1, QUARTZ.low);
      if (w >= 9) {
        // a bow window
        for (int a = c - 2; a <= c + 2; a++) {
          boolean side = Math.abs(a - c) == 2;
          f.put(a, y0 + 5, 1, QUARTZ.full);
          for (int y = y0 + 6; y < y0 + 10; y++) {
            f.put(a, y, 1, side ? QUARTZ.full : GLASS);
            f.put(a, y, 0, side ? QUARTZ.full : y % 3 == 0 ? WARM : ROSE);
          }
          f.put(a, y0 + 10, 1, side ? s.tiles.step[in] : s.tiles.full);
        }
        for (int a : new int[] {1, w - 2}) if (Math.abs(a - c) > 2) window(f, a, 1, y0 + 6, 4, new Look(), false);
      } else {
        window(f, 1, w / 2 - 1, y0 + 6, 4, new Look(), true);
        window(f, w - w / 2, w / 2 - 1, y0 + 6, 4, new Look(), true);
      }
    }
    cornice(x0, z0, x1, z1, top, QUARTZ);
    int cx = (x0 + x1) / 2, cz = (z0 + z1) / 2;
    switch (s.roof) {
      case BARREL -> barrel(x0, z0, x1, z1, top + 1, out, s.tiles);
      case FLAT -> {
        teeth(x0, z0, x1, z1, top + 1, QUARTZ, s.tiles);
        box(x0 + 1, top + 1, z0 + 1, x1 - 1, top + 1, z1 - 1, STONE);
      }
      case ROUND -> {
        double r = Math.min(w, deep) / 2.0 - 0.9;
        teeth(x0, z0, x1, z1, top + 1, QUARTZ, s.tiles);
        box(x0 + 1, top + 1, z0 + 1, x1 - 1, top + 1, z1 - 1, ROSE);
        for (int k = 2; k < 4; k++) disc(cx, cz, r, top + k, k == 3 ? BRONZE.full : QUARTZ.full);
        dome(cx, cz, r, top + 4, 0.9, s.tiles, s.tiles == GREEN ? TEAL.full : GREEN.full, 8);
      }
      default -> mansard(x0, z0, x1, z1, top + 1, 5, s.tiles, true);
    }
  }

  /** A barrel roof of copper with ribs and a round window in its gable. */
  static void barrel(int x0, int z0, int x1, int z1, int y, int front, Mat tiles) {
    Face f = face(x0, z0, x1, z1, front);
    int w = front % 2 == 0 ? x1 - x0 + 1 : z1 - z0 + 1, len = front % 2 == 0 ? z1 - z0 + 1 : x1 - x0 + 1;
    double c = (w - 1) / 2.0, r = w / 2.0, tall = Math.min(1, 5.0 / r);
    for (int d = 0; d < len; d++)
      for (int a = 0; a < w; a++)
        for (int k = 0; k <= r * tall; k++) {
          double q = Math.hypot(a - c, (k + 0.2) / tall);
          if (q > r) continue;
          boolean gable = d == 0 || d == len - 1, skin = q > r - 1.2;
          f.put(a, y + k, -d, skin ? gable ? QUARTZ.full : d % 4 == 2 ? BRONZE.full : tiles.full : gable ? q < 1 ? GOLD : GLASS : d == 1 ? WARM : tiles.full);
        }
    for (int d = 0; d < len; d++) f.put((int) c, y + (int) (r * tall - 0.2) + 1, -d, d == 0 || d == len - 1 ? BRONZE.full : BRONZE.low);
  }

  static void shops() {
    // the clockmaker's
    shop(74, 84, -10, 10, 5, SOUTH, new Shop(2, STONE, INK, AQUA, BARREL, GREEN, 5, Block.NOTE_BLOCK));
    for (int x = 74; x <= 84; x++)
      for (int y = 11; y <= 16; y++) {
        // its front is one great dial
        double q = Math.hypot(x - 79, y - 13.5);
        if (q < 3.5) set(x, y, -9, q < 2.5 ? DARK : GOLD);
        else if (x > 74 && x < 84) for (int d = 0; d < 2; d++) set(x, y, -9 - d, d == 0 ? AIR : STONE);
      }
    prop("clock", "turn", 79.5, 14, -7.7, YAW[SOUTH], 0.62);
    turret(85, -10, 10);
    prop("signgear", "idle", 74.5, 9.4, -8, YAW[SOUTH], 1);   // on the pillar beside the awning
    // the bakery, with its chimney
    int zb = bend(86) - 10, zo = bend(116) - 10;
    shop(86, 93, zb, 10, 5, SOUTH, new Shop(2, ROSE, PINK, PINK, STEEP, GREEN, 2, Block.HAY_BLOCK));
    for (int k = 0; k < 4; k++) for (int x = 86 + k; x <= 93 - k; x++) for (int y = 17 + 2 * k; y < 19 + 2 * k; y++) set(x, y, zb, x < 88 + k && k < 3 || x > 91 - k && k < 3 || k == 3 ? QUARTZ.full : ROSE);
    for (int x = 89; x <= 90; x++) for (int y = 18; y <= 20; y++) {
      set(x, y, zb, GLASS);
      set(x, y, zb - 1, WARM);
    }
    // one window over the flowers, clear of the clockmaker's turret
    box(87, 11, zb, 92, 14, zb, ROSE);
    window(face(86, zb - 9, 93, zb, SOUTH), 2, 4, 11, 4, new Look(), true);
    for (int x = 87; x <= 92; x++) {
      set(x, 10, zb + 1, QUARTZ.full);
      set(x, 11, zb + 1, x % 2 == 0 ? Block.POTTED_ALLIUM : Block.POTTED_PINK_TULIP);
    }
    box(91, 16, zb - 8, 92, 25, zb - 7, Block.BRICKS);
    box(91, 25, zb - 8, 92, 25, zb - 7, BRONZE.full);
    set(91, 26, zb - 8, Block.CAMPFIRE);
    prop("signgear", "idle", 86.5, 9.4, zb + 2, YAW[SOUTH], 1);
    cafe(103, bend(100) - 14);
    // the oil bar
    shop(116, 122, zo, 10, 5, SOUTH, new Shop(2, ASHLAR.full, INK, AQUA, FLAT, TEAL, 3, Block.BARREL));
    oilBar(116, 122, zo);
    prop("signgear", "idle", 122.5, 9.4, zo + 2, YAW[SOUTH], 1);
    // walls beside the stair to the terrace
    for (int z = bend(112) - 30; z <= bend(112) - 10; z++)
      for (int x : new int[] {109, 115}) {
        int l = (int) quarter(112, z);
        for (int y = 5; y <= l + 1; y++) set(x, y, z, ASHLAR.full);
        set(x, l + 2, z, QUARTZ.low);
      }
  }

  /** An edge of stone for the terrace's lawn, where its side would show. */
  static void terraceEdge() {
    for (int x = 86; x <= 133; x++)
      for (int z = bend(x) - 36; z <= bend(x) - 20; z++) {
        if (!get(x, HIGH, z).equals(GRASS)) continue;
        for (int d = 0; d < 4; d++)
          if (empty(x + DX[d], HIGH, z + DZ[d])) {
            set(x, HIGH, z, ASHLAR.full);
            if (get(x, HIGH + 1, z).equals(Block.ALLIUM)) set(x, HIGH + 1, z, Block.AIR);
            break;
          }
      }
  }

  /** A little round corner turret that hangs on a house. */
  static void turret(int x, int z, int y) {
    disc(x, z, 1, y - 1, BRONZE.full);
    for (int k = 0; k < 8; k++)
      for (int dz = -2; dz <= 2; dz++)
        for (int dx = -2; dx <= 2; dx++) {
          double d = Math.hypot(dx, dz);
          if (d > 2.3) continue;
          set(x + dx, y + k, z + dz, k == 0 || k == 7 ? QUARTZ.full : d < 1.2 ? WARM : dx == 0 || dz == 0 ? GLASS : QUARTZ.full);
        }
    for (int k = 0; k < 7; k++) disc(x, z, 2.6 - k * 0.38, y + 8 + k, k % 3 == 2 ? TEAL.full : GREEN.full);
    set(x, y + 15, z, GOLD);
    set(x, y + 16, z, ROD);
  }

  /** The oil bar: an open counter, barrels behind it, and a copper tank on the roof with pipes down the front. */
  static void oilBar(int x0, int x1, int front) {
    for (int x = x0 + 1; x < x1; x++) {
      for (int y = 5; y <= 7; y++) for (int d = 0; d < 3; d++) set(x, y, front - d, AIR);
      if (x != x0 + 3) {
        set(x, 5, front, COPPER.full);
        set(x, 6, front, BRONZE.low);
      }
      for (int y = 5; y <= 7; y++) set(x, y, front - 3, y == 7 ? WARM : Block.BARREL.withProperty("facing", "south"));
      if (x % 2 == 0) set(x, 7, front - 1, HANGING);
    }
    for (int x : new int[] {x0, x1}) for (int y = 6; y <= 21; y++) set(x, y, front + 1, y % 5 == 1 ? BRONZE.full : TUBE);
    int cy = 20, cz = front - 4;
    for (int x = x0; x <= x1; x++)
      for (int y = cy - 3; y <= cy + 3; y++)
        for (int z = cz - 3; z <= cz + 3; z++) {
          double q = Math.hypot(y - cy, z - cz);
          if (q > (x == x0 || x == x1 ? 1.6 : 2.7)) continue;
          set(x, y, z, x == x0 || x == x1 ? q < 1.2 ? GOLD : BRONZE.full : x == x0 + 1 || x == x1 - 1 || x == x0 + 3 ? BRONZE.full : VERDIGRIS);
        }
    for (int x : new int[] {x0, x1}) for (int z = front + 1; z >= front - 1; z--) set(x, 21, z, TUBE);
    for (int y = 23; y <= 25; y++) set(x0 + 3, y, cz, y == 25 ? GOLD : TUBE);
  }

  /** A round café under a pink dome, open to the street. */
  static void cafe(int cx, int cz) {
    for (int z = -7; z <= 7; z++)
      for (int x = -7; x <= 7; x++) {
        double d = Math.hypot(x, z), a = degrees(x, z);
        boolean post = Math.abs(off(a, 45)) < 9;
        int X = cx + x, Z = cz + z;
        if (d <= 4.6) {
          boolean shell = d > 3.6;
          for (int y = 5; y <= 9; y++)
            set(X, y, Z, shell ? post ? QPILLAR : z > 2 && Math.abs(x) < 2 && y < 9 ? AIR : y == 5 ? INK.full : y == 9 ? QUARTZ.full : GLASS : y == 5 && d < 1.5 ? Block.BARREL : y == 9 ? WARM : AIR);
          set(X, 10, Z, shell ? BRONZE.full : ROSE);
        } else if (d <= 6.3) {
          Mat m = Math.floorMod((int) Math.floor(a / 15), 2) == 0 ? CORAL : QUARTZ;
          set(X, d < 5.5 ? 9 : 8, Z, d < 5.5 ? m.low : m.high);
        }
      }
    dome(cx, cz, 4.4, 11, 0.95, PINK, GREEN.full, 8);
    for (int k = -1; k <= 1; k += 2) {
      // tables and stools
      int x = cx + k * 4, z = cz + 6;
      set(x, 5, z, Block.PALE_OAK_FENCE);
      set(x, 6, z, QUARTZ.low);
      set(x + k, 5, z, PINK.low);
    }
  }

  static void lowerShops() {
    int y0 = LOW + 1, z = bend(107) + 20;
    shop(86, 90, bend(88) + 20, 7, y0, NORTH, new Shop(1, ROSE, INK, CORAL, STEEP, GREEN, 2, Block.HONEYCOMB_BLOCK));
    shop(102, 108, z, 9, y0, NORTH, new Shop(1, STONE, PINK, AQUA, BARREL, GREEN, 3, Block.BARREL));
    prop("signgear", "idle", 108.5, y0 + 4.4, z - 1, YAW[NORTH], 1);
    shop(110, 115, bend(113) + 20, 7, y0, NORTH, new Shop(1, ROSE, INK, CORAL, ROUND, OLIVE, 2, Block.BOOKSHELF));
  }


  /** An arched footbridge from the garden terrace over the street to a round tower at the water. */
  static void footbridge(int x, int landing, int radius) {
    int c = bend(x), z0 = c - 23, z1 = c + landing - radius + 1, cz = c + landing;
    tower(x, cz, radius + 0.4, LOW + 1, HIGH - 1, 8, GEARTOP, new Look());
    // an open lantern room on the tower instead of a roof
    for (int y = HIGH; y < HIGH + 16; y++) disc(x, cz, radius + 4, y, AIR);
    disc(x, cz, radius + 0.6, HIGH, CALCITE.full);
    for (int z = -radius - 1; z <= radius + 1; z++)
      for (int dx = -radius - 1; dx <= radius + 1; dx++) {
        double d = Math.hypot(dx, z);
        if (d <= radius + 0.6 && d > radius - 0.4) balustrade(x + dx, cz + z, HIGH, false);
      }
    for (int d = 0; d < 4; d++) {
      int px = x + (d % 2 * 2 - 1) * (radius - 2), pz = cz + (d / 2 * 2 - 1) * (radius - 2);
      box(px, HIGH + 1, pz, px, HIGH + 5, pz, QPILLAR);
    }
    disc(x, cz, radius - 0.6, HIGH + 6, QUARTZ.full);
    dome(x, cz, radius - 1.1, HIGH + 7, 1, GREEN, TEAL.full, 8);
    set(x, HIGH + 5, cz, HANGING);
    for (int z = z0; z <= z1; z++)
      for (int dx = -2; dx <= 2; dx++) {
        int v = z - c;
        double s = Math.abs(v + 1.5) / 10.5, t = Math.abs(v - 14.5) / 4.0;
        int under = s < 1 ? (int) Math.floor(HIGH - 1.5 - 4.5 * (1 - Math.sqrt(1 - s * s))) : t < 1 ? (int) Math.floor(HIGH - 1.5 - 4 * (1 - Math.sqrt(1 - t * t))) : v < -11 ? HIGH - 2 : 5;
        if (v > -21) for (int y = Math.min(under + 1, HIGH - 1); y < HIGH; y++) set(x + dx, y, z, Math.abs(dx) < 2 ? ASHLAR.full : y == under + 1 ? QUARTZ.full : STONE);
        set(x + dx, HIGH, z, Math.abs(dx) == 2 ? QUARTZ.full : CALCITE.full);
        for (int y = HIGH + 1; y < HIGH + 5; y++) set(x + dx, y, z, AIR);
        if (Math.abs(dx) == 2 && v > -21 && z < z1) balustrade(x + dx, z, HIGH, Math.floorMod(v, 8) == 2);
      }
    for (int dx = -1; dx <= 1; dx++) for (int z = z1 - 1; z <= z1 + 2; z++) for (int y = HIGH + 1; y < HIGH + 4; y++) set(x + dx, y, z, AIR);
  }

  /** A round pavilion in the harbour, on a little arch from the head of the long bridge. */
  static void lookout() {
    int cx = 127, cz = bend(127) + 28;
    for (int z = cz - 10; z <= cz + 5; z++)
      for (int x = cx - 5; x < BRIDGE; x++) {
        double d = Math.hypot(x - cx, z - cz);
        int v = z - bend(x);
        if (d <= 4.3) {
          for (int y = BOTTOM; y < 4; y++) set(x, y, z, y > LAKE && d < 3.4 ? ASHLAR.full : y == 3 ? QUARTZ.full : STONE);
          set(x, 4, z, d < 1.5 ? COPPER.full : d < 3.2 ? QUARTZ.full : STONE);
        } else if (v > 18 && v < 26 && x >= 128 && x <= 130) {
          for (int y = BOTTOM; y < 4; y++) set(x, y, z, y < 1 + (v == 19 || v == 24 ? -1 : v == 25 ? -9 : 1) ? y <= LAKE ? WATER : AIR : ASHLAR.full);
          set(x, 4, z, QUARTZ.full);
        }
      }
    for (int d = 0; d < 4; d++) {
      int px = cx + (d % 2 * 2 - 1) * 3, pz = cz + (d / 2 * 2 - 1) * 3;
      box(px, 5, pz, px, 9, pz, QPILLAR);
    }
    disc(cx, cz, 4.3, 10, QUARTZ.full);
    disc(cx, cz, 2.4, 10, WARM);
    dome(cx, cz, 3.9, 11, 1, GREEN, TEAL.full, 8);
    set(cx, 9, cz, HANGING);
  }

  static void longBridge() {
    int c = 12;
    for (int x = STREET_END + 1; x <= BRIDGE_END + 1; x++) {
      double l = deck(x), s = 9;
      for (int centre : new int[] {139, 153, 167}) s = Math.min(s, Math.abs(x - centre));
      int top = (int) Math.floor(l);
      double arch = s > 5.6 ? BOTTOM - 1 : LAKE + (l - 1.7 - LAKE) * Math.sqrt(1 - s * s / 33.0);
      boolean pier = s > 5.6;
      for (int v = -9; v <= 9; v++) {
        int z = c + v, g = Math.abs(v);
        if (x < BRIDGE && g > 6) continue;
        if (g <= 8) for (int y = LAKE + 1; y < 40; y++) set(x, y, z, AIR);
        if (g <= 6) {
          for (int y = BOTTOM; y < top; y++) if (y > arch) set(x, y, z, g < 6 ? ASHLAR.full : y < arch + 1.3 ? QUARTZ.full : STONE);
          Mat m = g == 5 ? CALCITE : QUARTZ;
          set(x, top, z, g == 6 ? QUARTZ.full : m.full);
          if (l > top) set(x, top + 1, z, m.low);
          if (g == 6 && x > 130) balustrade(x, z, l, s == 7);
        } else if (g == 7 && !pier) set(x, top, z, QUARTZ.high);
        else if (pier && g <= 8 && (g == 7 || s >= 7)) {
          for (int y = BOTTOM; y <= top; y++) set(x, y, z, y == top || y == LAKE + 1 ? QUARTZ.full : ASHLAR.full);
          if (g == 7) set(x, top + 1, z, QUARTZ.low);
        }
      }
      if (s == 7) for (int k = -1; k <= 1; k += 2) {
        // a lamp on every pier, a lantern by the water
        int y = (int) Math.ceil(l) + 3, z = c + k * 6;
        set(x, y, z, AIR);
        prop("lamp", "idle", x + 0.5, y, z + 0.5, YAW[k < 0 ? SOUTH : NORTH], 1);
        set(x, LAKE + 4, c + k * 9, QUARTZ.full);
        set(x, LAKE + 3, c + k * 9, CHAIN);
        set(x, LAKE + 2, c + k * 9, HANGING);
      }
      if (s < 5 && x % 3 == 0) for (int k = -8; k <= 8; k += 4) set(x, BOTTOM, c + k, SEA);
    }
    // the far gate, a tunnel into the mountain behind a ring of teeth
    for (int x = BRIDGE_END + 1; x <= FAR + 10; x++)
      for (int v = -14; v <= 14; v++) {
        int z = c + v, g = Math.abs(v);
        boolean gate = x >= FAR;
        if (!gate && g > 10) continue;
        for (int y = BOTTOM; y <= (gate ? 21 : 60); y++) {
          double q = y <= 10 ? g : Math.hypot(v, y - 10);
          Block b = y < 4 ? ASHLAR.full : y == 4 ? g > 6 ? ROSE : g == 5 ? QUARTZ.full : CALCITE.full : AIR;
          if (gate && y > 4) {
            double edge = gearEdge(9, degrees(v, Math.max(0.01, y - 10)) / 22.5, 1);
            if (q < 6) b = x > FAR + 5 ? Block.BLACK_CONCRETE : AIR;
            else if (x == FAR && q < 7) b = GOLD;
            else if (x == FAR && q < 8.4) b = QUARTZ.full;
            else if (x == FAR && q < 10 && edge > 9.5) b = BRONZE.full;
            else b = y == 21 ? QUARTZ.full : g == 14 || g == 10 ? QPILLAR : STONE;
          }
          set(x, y, z, b);
        }
        if (gate && x < FAR + 8 && (g + 1) % 4 < 2) set(x, 22, z, GREEN.full);
        if (!gate && (g == 10 || x == BRIDGE_END + 1 && g >= 6)) balustrade(x, z, 4, g == 10 && (x % 4 == 0 || x == BRIDGE_END + 1));
      }
    for (int k = -1; k <= 1; k += 2) obelisk(130, c + k * 10, 5, 13);
  }

  static void streetLamp(int x, double v, int side) {
    double z = bend(x) + v;
    prop("lamp", "idle", x + 0.5, quarter(x, (int) Math.floor(z)) + 1, z, YAW[side], 1);
    obstacle(x + 0.5, z, 0.5);
  }

  static void streetLights() {
    for (int x = 87; x <= 117; x += 10) prop("lamp", "idle", x + 0.5, 7, bend(x) + 6.5, YAW[NORTH], 1); // on the railing
    for (int x : new int[] {77, 85, 94, 109, 115, 123}) streetLamp(x, x == 77 ? -7 : -7.5, SOUTH); // the first clear of an awning
    // the terrace by the lake: a lamp in either corner at the parapet, and a bench at the house, which looks at the water
    for (int k = -1; k <= 1; k += 2) {
      prop("lamp", "idle", 130.4, 5, -4 + k * 3.4, YAW[WEST], 1);
      obstacle(130.4, -4 + k * 3.4, 0.5);
    }
    prop("bench", "idle", 123.6, 5, -4, YAW[EAST], 1);
    for (int k = -1; k <= 1; k++) obstacle(123.6, -4 + k * 0.7, 0.5);
    // crates and barrels where nobody walks
    Block lid = Block.BARREL.withProperty("facing", "up"), side = Block.BARREL.withProperty("facing", "south");
    int[][] stacks = {{85, -9, 3}, {94, -9, 1}, {98, -10, 2}, {123, -9, 2}, {123, -10, 1}, {73, -9, 1}};
    for (int[] q : stacks) for (int i = 0; i < q[2]; i++) set(q[0], 5 + i, bend(q[0]) + q[1], i % 2 == 0 ? lid : side);
    for (int[] q : new int[][] {{92, 19, 2}, {109, 20, 2}, {102, 19, 1}, {110, 19, 1}}) for (int i = 0; i < q[2]; i++) set(q[0], LOW + 1 + i, bend(q[0]) + q[1], i % 2 == 0 ? lid : side);
    // the works in the wall at the back of the first gap: a gear and its pipes
    int zw = bend(96) - 20;
    for (int x = 94; x <= 98; x++) for (int y = 5; y <= 12; y++) set(x, y, zw, x == 94 || x == 98 || y == 12 ? QUARTZ.full : TEAL.full);
    cog(96.5, 8.6, zw + 2.4, SOUTH, 0.8f, false); // before the pipes
    for (int y = 5; y <= 12; y++) {
      set(94, y, zw + 1, y == 8 ? RED : TUBE);
      set(98, y, zw + 1, y == 10 ? RED : TUBE);
    }
    // gears in two arches of the long wall
    cog(100.5, 21, bend(103) - 31.2, SOUTH, 1.05f, true);
    cog(116.5, 21, bend(116) - 31.2, SOUTH, 1.05f, false);
    prop("clockpost", "idle", 105.5, 5, bend(105) + 5.5, YAW[NORTH], 1);
    obstacle(105.5, bend(105) + 5.5, 0.5);
    prop("umbrella", "idle", 107.2, 5, bend(107) - 6.6, YAW[SOUTH], 1);
    obstacle(107.2, bend(107) - 6.6, 0.4);
    for (int x : new int[] {82, 97, 121}) prop("bench", "idle", x + 0.5, 5, bend(x) + 5.4, YAW[NORTH], 1);
    prop("stall", "idle", 112.5, 5, bend(112) - 8.6, YAW[SOUTH], 1);
    prop("stall", "idle", 98.5, LOW + 1, bend(98) + 12.3, YAW[SOUTH], 1);
    obstacle(112.5, bend(112) - 8.6, 1.4);
    for (int k = -1; k <= 1; k++) obstacle(98.5 + k, bend(98) + 12.3, 0.6);
    // boats in the harbour
    prop("gondola", "idle", 100.5, LAKE + 0.75, bend(100) + 34.5, YAW[EAST], 1);
  }

  // what those who walk about in it need to know

  static final List<double[]> STREET = new ArrayList<>();
  static final List<Spot> SPOTS = new ArrayList<>();
  static final int GRID_X = 44, GRID_Z = -60;
  /** Where something stands in the streets, block by block. */
  static final boolean[][] TAKEN = new boolean[FAR + 8 - GRID_X][121];

  static void spot(String kind, double x, double z, double yaw) {
    SPOTS.add(new Spot(kind, x, height(x, z) + 1, z, yaw));
  }

  static void walks() {
    for (int i = 0; i < TAKEN.length; i++)
      for (int k = 0; k < TAKEN[i].length; k++) {
        int x = GRID_X + i, z = GRID_Z + k;
        double l = floor(x, z);
        boolean taken = Double.isNaN(l);
        if (!taken) {
          int y = (int) Math.ceil(l) + 1;
          taken = get(x, (int) Math.floor(l), z) == WATER;
          for (int e = 0; e < 3; e++) taken |= !empty(x, y + e, z);
          for (int d = 0; d < 4; d++) taken |= x >= QUARTER && floor(x + DX[d], z + DZ[d]) < l - 0.9;
        }
        TAKEN[i][k] = taken;
      }
    for (double x = FAR + 1; x > 47; x -= 1.5) {
      double z = x > 84 ? smooth(x) + 0.5 - Math.clamp((126 - x) / 4, 0, 1) : 0.5 - Math.clamp((x - 74) / 10, 0, 1);
      STREET.add(new double[] {x, height(x, z) + 1, z});
    }
    double n = YAW[NORTH], e = YAW[EAST], s = YAW[SOUTH], w = YAW[WEST];
    for (int x : new int[] {82, 97, 121}) spot("bench", x + 0.5, bend(x) + 4.5, n);
    spot("stall", 87.5, bend(87) - 5.5, s);
    spot("stall", 112.5, bend(112) - 6.5, s);
    spot("stall", 98.5, bend(98) + 14, n);
    spot("door", 79.5, -6.5, s);
    spot("door", 88.5, bend(86) - 6.5, s);
    spot("door", 103.5, bend(100) - 6.5, s);
    spot("door", 119.5, bend(116) - 6.5, s);
    spot("door", 105.5, bend(107) + 17.5, n);
    spot("door", 113.5, bend(113) + 17.5, n);
    spot("workbench", 83.5, -6.5, s);
    spot("workbench", 101.5, bend(101) + 13, s);
    for (int x : new int[] {144, 153, 162}) spot("railing", x + 0.5, x == 153 ? 17.2 : 7.8, x == 153 ? s : n);
    spot("railing", 118.5, bend(118) + 16.8, s);
    spot("railing", 129.5, 28.5, s);
    for (int x : new int[] {86, 106}) spot("lamp", x + 1.8, bend(x) + 4.5, w);
    spot("lamp", 86.8, -5.5, s);
    spot("corner", 75.5, 3.5, e);
    spot("corner", 110.5, bend(111) - 6.5, s);
    spot("corner", 129.5, 6.5, w);
    spot("corner", 92.5, bend(92) + 14.5, e);
    for (int x : new int[] {78, 86, 94, 102, 110, 118, 126}) spot("fight", x + 0.5, bend(x) - 1, w);
    spot("fight", 98.5, bend(98) + 14.5, w);
    spot("fight", 107.5, bend(107) + 14.5, e);
    spot("fight", 140.5, 12.5, w);
    spot("fight", 153.5, 12.5, w);
  }

  /** The middle of the walk as {x, y, z}, from the far gate over the long bridge and along Lantern Street to the plaza. */
  public static List<double[]> street() {
    return Collections.unmodifiableList(STREET);
  }

  /** Places where something can happen: bench, stall, door, workbench, railing, lamp, corner, fight. */
  public static List<Spot> spots() {
    return Collections.unmodifiableList(SPOTS);
  }

  // ---------------------------------------------------------------- the lake and the mountains

  /**
   * Lamps on walls and balustrades, each on a pedestal below its place. In the demo's pack the standing copper lantern looks
   * like the street lamp, three blocks tall from one block below its own. Of places closer together than {@code apart}, the first is taken.
   */
  static void wallLamps(List<int[]> places, double apart) {
    List<int[]> taken = new ArrayList<>();
    for (int[] p : places) {
      if (taken.stream().anyMatch(t -> Math.hypot(t[0] - p[0], t[2] - p[2]) < apart)) continue;
      taken.add(p);
      set(p[0], p[1] - 1, p[2], QUARTZ.full);
      for (int y = 0; y < 3; y++) set(p[0], p[1] + y, p[2], y == 1 ? LANTERN : AIR);
    }
  }

  static void outside() {
    // quay
    for (int z = -ISLAND - 2; z <= ISLAND + 2; z++)
      for (int x = -ISLAND - 2; x <= ISLAND + 2; x++) {
        double r = Math.hypot(x, z), a = degrees(x, z), t = Math.abs(off(a, 3.75)) * Math.PI / 180 * r;
        if (r > ISLAND - 1 && r <= ISLAND + 0.5) {
          for (int y = BOTTOM; y <= 4; y++) set(x, y, z, y < LAKE + 1 ? Block.STONE_BRICKS : y == 4 ? QUARTZ.full : ASHLAR.full);
          set(x, 5, z, QUARTZ.full);
          if (t < 1.8) set(x, 6, z, GREEN.low);
        } else if (r > ISLAND && r <= ISLAND + 1.5 && t < 1) for (int y = BOTTOM; y <= 3; y++) set(x, y, z, PILLAR);
      }
    // bridges to the shore
    List<int[]> posts = new ArrayList<>();
    for (int z = -170; z <= 170; z++)
      for (int x = -170; x <= 170; x++) {
        double r = Math.hypot(x, z), l = lane(x, z), a = degrees(x, z);
        if (r < ISLAND - 2 || r > 168 || l > 5 || Math.abs(a - 180) < 20 || Math.abs(off(a, 360)) < 20) continue;
        double s = Math.abs(off(r - 118, 16));
        double arch = s > 6 ? -9 : -3 + 5.4 * Math.sqrt(1 - s * s / 36);
        for (int y = BOTTOM; y <= 3; y++) if (y > arch) set(x, y, z, y == 3 ? QUARTZ.full : ASHLAR.full);
        // like the street: a red walk along the railing, a white curb, a pale road
        set(x, 4, z, l > 4 ? QUARTZ.full : l > 2.6 ? ROSE : l > 1.9 ? QUARTZ.full : STONE);
        if (l > 4) railing(x, z, s < 1.6, s < 0.6, s > 7);
        else for (int y = 5; y < 7; y++) set(x, y, z, AIR);
        if (l > 4.2 && s > 7.5) posts.add(new int[] {x, 7, z});
      }
    posts.sort(Comparator.comparingInt(p -> -Math.abs(p[0]) - Math.abs(p[2])));
    wallLamps(posts, 2);
    mountains();
  }

  /** One range round the lake: broad peaks that run into each other, green and wooded at the foot, bare where it is steep, with snow on top. */
  static void mountains() {
    int n = 196, w = 2 * n + 1;
    List<double[]> peaks = new ArrayList<>();
    for (int i = 0; i < 20; i++) {
      double a = i * 18 + chance(i, 1, 1) * 9, west = Math.abs(off(a - 180, 360));
      double h = (i % 3 == 0 ? 50 : i % 3 == 1 ? 32 : 40) + 10 * chance(i, 2, 1), r = 184 + 8 * chance(i, 3, 1);
      if (west < 30) h *= 0.7; // the palace stands before the sky
      peaks.add(new double[] {r * Math.cos(Math.toRadians(a)), r * Math.sin(Math.toRadians(a)), h, 26 + h * 0.3});
    }
    double[][] heights = new double[w][w];
    for (int i = 0; i < w; i++)
      for (int k = 0; k < w; k++) {
        int x = i - n, z = k - n;
        double r = Math.hypot(x, z), bay = x < 0 ? 0 : 24 * Math.exp(-Math.pow((z - 12) / 34.0, 2));
        double shore = LAKE - 6 + Math.clamp((r - bay - 152) / 14, 0, 1) * 12 + noise(x / 9.0, z / 9.0, 5) * 5 - 2, sum = 0;
        for (double[] p : peaks) {
          double q = Math.hypot(x - p[0], z - p[1]) / p[3], f = 1.22 - Math.sqrt(q * q + 0.13); // round at the top
          if (f > 0) sum += Math.pow(p[2] * Math.pow(f, 1.15), 3);
        }
        // crests and gullies, coarse and fine
        double crest = 1 - Math.abs(2 * noise(x / 19.0, z / 19.0, 21) - 1), fine = 1 - Math.abs(2 * noise(x / 8.0, z / 8.0, 22) - 1);
        double rise = Math.cbrt(sum) * (0.66 + 0.46 * crest + 0.1 * fine);
        rise *= ease((r - bay - 154) / 26); // off the water and the ends of the bridges
        rise *= 0.45 + 0.55 * ease((lane(x, z) - 4) / 22); // a saddle at the end of every avenue
        if (x > 100) rise *= Math.max(ease((Math.abs(z - 12) - 18) / 24.0), ease((x - FAR) / 14.0)); // the long bridge and its gate
        heights[i][k] = shore + rise;
      }
    for (int i = 0; i < w; i++)
      for (int k = 0; k < w; k++) {
        int x = i - n, z = k - n;
        double r = Math.hypot(x, z), h = heights[i][k], steep = 0;
        if (r < 145 || r > n) continue;
        for (int d = 0; d < 4; d++) steep = Math.max(steep, Math.abs(h - heights[Math.clamp(i + 4 * DX[d], 0, w - 1)][Math.clamp(k + 4 * DZ[d], 0, w - 1)]) / 4);
        int top = (int) Math.floor(h), low = top;
        for (int d = 0; d < 4; d++) low = Math.min(low, (int) Math.floor(heights[Math.clamp(i + DX[d], 0, w - 1)][Math.clamp(k + DZ[d], 0, w - 1)]));
        double wave = noise(x / 11.0, z / 11.0, 8), snow = 21 + 7 * wave + 4 * steep, green = 19 + 8 * wave - 3 * steep;
        for (int y = Math.max(BOTTOM, top - 26); y <= top; y++) {
          boolean skin = y > top - 2;
          Block b = Math.floorMod((int) Math.floor((y + 6 * noise(x / 17.0, z / 17.0, 12)) / 5), 3) == 0 ? Block.ANDESITE : Block.CLAY; // broad beds of pale rock
          if (y <= LAKE + 1) b = Block.SAND;
          else if (skin && h > snow) b = Block.SNOW_BLOCK;
          else if ((skin || y > low) && h < green) b = MOSS;
          set(x, y, z, b);
        }
        int layers = (int) ((h - top) * 8);
        if (h > snow && layers > 0) set(x, top + 1, z, Block.SNOW.withProperty("layers", "" + layers));
        boolean wood = noise(x / 10.0, z / 10.0, 14) > 0.42;
        if (top > LAKE + 1 && h < green && steep < 1.4 && chance(x, 77, z) < (wood ? 0.05 : 0.012) && lane(x, z) > 7) cypress(x, top + 1, z, 6 + (int) (chance(x, 78, z) * 5));
      }
  }

  private static double ease(double t) {
    t = Math.clamp(t, 0, 1);
    return t * t * (3 - 2 * t);
  }

  // ---------------------------------------------------------------- joining blocks up

  static String property(Block b, String name) {
    return b.getProperty(name);
  }

  static int facing(Block b) {
    String f = property(b, "facing");
    for (int d = 0; d < 4; d++) if (DIR[d].equals(f)) return d;
    return -1;
  }

  static boolean isStairs(Block b) {
    return b.name().endsWith("_stairs");
  }

  /** Gives stairs their corners and joins walls, panes and bars to what is next to them, as the game would. */
  static void join() {
    int known = colours + 1;
    byte[] kind = new byte[known]; // 1 stairs, 2 pane or bars, 3 wall
    boolean[] solid = new boolean[known];
    for (int i = 1; i < known; i++) {
      Block b = palette[i];
      String n = b.name();
      kind[i] = (byte) (isStairs(b) ? 1 : n.endsWith("_pane") || n.endsWith("_bars") ? 2 : n.endsWith("_wall") ? 3 : 0);
      solid[i] = b.registry().occludes() || n.endsWith("_glass");
    }
    short[] before = CELLS.clone();
    Map<Block, Block> seen = new HashMap<>();
    for (int y = BOTTOM; y < TOP; y++)
      for (int z = -R + 1; z < R - 1; z++)
        for (int x = -R + 1; x < R - 1; x++) {
          int c = cell(x, y, z), k = kind[before[c]];
          if (k == 0) continue;
          Block b = palette[before[c]];
          if (k == 1) set(x, y, z, b.withProperty("shape", shape(before, kind, b, x, y, z)));
          else {
            boolean[] on = new boolean[4];
            for (int d = 0; d < 4; d++) {
              int o = before[cell(x + DX[d], y, z + DZ[d])];
              on[d] = o != 0 && (solid[o] || kind[o] == 2 || kind[o] == 3);
            }
            int above = y + 1 < TOP ? before[cell(x, y + 1, z)] : 0;
            for (int d = 0; d < 4; d++)
              b = b.withProperty(DIR[d], k == 2 ? on[d] ? "true" : "false" : !on[d] ? "none" : above != 0 && solid[above] ? "tall" : "low");
            if (k == 3) {
              boolean line = on[0] && on[2] && !on[1] && !on[3] || on[1] && on[3] && !on[0] && !on[2];
              b = b.withProperty("up", line && above == 0 ? "false" : "true");
            }
            set(x, y, z, b);
          }
        }
  }

  static String shape(short[] before, byte[] kind, Block b, int x, int y, int z) {
    int f = facing(b);
    String half = property(b, "half");
    Block back = stairsAt(before, kind, x + DX[f], y, z + DZ[f], half);
    if (back != null) {
      int g = facing(back);
      if (g % 2 != f % 2 && free(before, kind, b, x, y, z, opposite(g))) return g == (f + 3 & 3) ? "outer_left" : "outer_right";
    }
    Block front = stairsAt(before, kind, x - DX[f], y, z - DZ[f], half);
    if (front != null) {
      int g = facing(front);
      if (g % 2 != f % 2 && free(before, kind, b, x, y, z, g)) return g == (f + 3 & 3) ? "inner_left" : "inner_right";
    }
    return "straight";
  }

  static Block stairsAt(short[] before, byte[] kind, int x, int y, int z, String half) {
    int i = before[cell(x, y, z)];
    return kind[i] == 1 && half.equals(property(palette[i], "half")) ? palette[i] : null;
  }

  static boolean free(short[] before, byte[] kind, Block b, int x, int y, int z, int d) {
    Block o = stairsAt(before, kind, x + DX[d], y, z + DZ[d], property(b, "half"));
    return o == null || facing(o) != facing(b);
  }

  // ---------------------------------------------------------------- building it all

  static {
    palette[0] = AIR;
    ground();
    outside();
    districts();
    palace();
    channel();
    falls();
    lanternStreet();
    terraceEdge();
    gardens();
    ringThings();
    Centre.build();
    lamps();
    walks();
    mend();
    join();
    Lights.hang();
    shine();
  }

  /** A model gives no light: an invisible block in the glass of every street lamp does. Comes last, nothing may take it for an obstacle. */
  private static void shine() {
    for (Prop p : PROPS) {
      if (!p.model().equals("lamp")) continue;
      int x = (int) Math.floor(p.x()), y = (int) Math.floor(p.y() + 2.63 * p.scale()), z = (int) Math.floor(p.z());
      if (empty(x, y, z)) set(x, y, z, Block.LIGHT.withProperty("level", "15"));
    }
  }

  private City() {}

  /** Everything in the world: a pure function of the coordinates. */
  public static Block at(int x, int y, int z) {
    return get(x, y, z);
  }

  /** Fills chunks with the city. Safe to use from several threads. */
  public static Generator generator() {
    return City::fill;
  }

  static void fill(GenerationUnit unit) {
    Point from = unit.absoluteStart(), to = unit.absoluteEnd();
    int x0 = Math.max(-R, from.blockX()), x1 = Math.min(R, to.blockX()), z0 = Math.max(-R, from.blockZ()), z1 = Math.min(R, to.blockZ());
    int y0 = Math.max(BOTTOM, from.blockY()), y1 = Math.min(TOP, to.blockY());
    for (int y = y0; y < y1; y++)
      for (int z = z0; z < z1; z++)
        for (int x = x0; x < x1; x++) {
          short i = CELLS[cell(x, y, z)];
          if (i != 0) unit.modifier().setBlock(x, y, z, palette[i]);
        }
  }

  /**
   * The height of the block a creature stands on, so its feet are at height + 1: 0 in the plaza, up to 4 on the ring
   * steps, and whatever the streets, stairs and bridges of the eastern quarter have; halves are slabs. Where a
   * footbridge passes over a street this is the street.
   */
  public static double height(double x, double z) {
    double centre = Centre.height(x, z);
    return Double.isNaN(centre) ? ground(x, z) : centre;
  }

  /** The floor without what Centre built on it; the only one of the two that may be asked while the city is being painted. */
  static double ground(double x, double z) {
    double r = Math.hypot(Math.floor(x) + 0.0, Math.floor(z) + 0.0);
    if (x >= QUARTER) {
      double l = floor((int) Math.floor(x), (int) Math.floor(z));
      return Double.isNaN(l) ? LAKE : l;
    }
    return r > ISLAND + 60 ? LAKE : r > 62 ? 4 : step(r);
  }

  /** True where a creature of this radius may not stand or walk because something is in the way. */
  public static boolean blocked(double x, double z, double room) {
    if (Centre.blocked(x, z, room)) return true;
    for (double[] o : OBSTACLES) if (Math.hypot(x - o[0], z - o[1]) < o[2] + room) return true;
    if (Math.hypot(x, z) + Math.min(room, 1) <= 63) return false;
    if (x < GRID_X + 1) return true;
    int far = (int) Math.ceil(room), cx = (int) Math.floor(x) - GRID_X, cz = (int) Math.floor(z) - GRID_Z;
    for (int i = cx - far; i <= cx + far; i++)
      for (int k = cz - far; k <= cz + far; k++) {
        double dx = Math.max(0, Math.abs(i + GRID_X + 0.5 - x) - 0.5), dz = Math.max(0, Math.abs(k + GRID_Z + 0.5 - z) - 0.5);
        if (Math.hypot(dx, dz) > room) continue;
        if (i < 0 || k < 0 || i >= TAKEN.length || k >= TAKEN[0].length || TAKEN[i][k]) return true;
      }
    return false;
  }

  /** The models that belong to the city. */
  public static List<Prop> props() {
    return Collections.unmodifiableList(PROPS);
  }
}
