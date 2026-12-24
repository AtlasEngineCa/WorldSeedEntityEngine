package showcase;

import static showcase.City.*;

import net.minestom.server.instance.block.Block;

import java.util.ArrayList;
import java.util.List;

/**
 * The city centre: what stands round the plaza in the west and north. A round portal with a gear and a clock in teal
 * glass stands before the palace, tall arcades with blue banners run to both sides of it, and in the north lies a high
 * terrace with a stair along its face and a gate in its wall. Painted last, over what City has made.
 *
 * <p>Angles are in degrees as in {@link City#degrees}: 180 is west, 270 north. The sector runs from the south-west
 * avenue to the north-east one.
 */
final class Centre {
  private Centre() {}

  /** Where the channel begins; nothing of the centre goes further out, except glass and water under its arches. */
  private static final double BACK = 63.6;
  /** The width of a bay of the arcades, half as wide as an arch of the channel, and where the first pier stands. */
  private static final double BAY = 5.625, FIRST = 16.875, LAST = FIRST + 4 * BAY;

  static void build() {
    clear();
    steps();
    water();
    for (int side = -1; side <= 1; side += 2) arcade(side);
    portal();
    List<int[]> posts = new ArrayList<>(List.of(new int[] {-7, FLOOR + 3, -52}, new int[] {7, FLOOR + 3, -52}));
    terrace(posts);
    gate();
    wallLamps(posts, 9);
    planting();
    seal();
    measure();
  }

  // ---------------------------------------------------------------- the ground

  static boolean sector(double x, double z) {
    double a = degrees(x, z);
    return a > 135 && a < 315 && !(lane(x, z) < 4 && (a < 150 || a > 300));
  }

  /** Degrees from due west, positive towards the north. */
  private static double west(double x, double z) {
    return degrees(x, z) - 180;
  }

  private static boolean mine(double x, double z) {
    double r = Math.hypot(x, z);
    return r >= 46 && r < BACK && sector(x, z);
  }

  private static void clear() {
    PROPS.removeIf(p -> p.y() < 20 && Math.hypot(p.x(), p.z()) > 46 && Math.hypot(p.x(), p.z()) < 67 && sector(p.x(), p.z()));
    OBSTACLES.removeIf(o -> Math.hypot(o[0], o[1]) > 46 && Math.hypot(o[0], o[1]) < 70 && sector(o[0], o[1]));
    for (int z = -64; z <= 64; z++)
      for (int x = -64; x <= 64; x++) if (mine(x, z)) for (int y = 1; y < 40; y++) set(x, y, z, AIR);
  }

  /** The floor of the ring steps: each rise is a low step half a block high and then a broad tread. */
  static double tread(double r) {
    double in = Math.min(r, 61.9) - 46, k = Math.floor(in / 4);
    return r >= 62 ? 4 : in - k * 4 < 1 ? k + 0.5 : k + 1;
  }

  private static void steps() {
    for (int z = -64; z <= 64; z++)
      for (int x = -64; x <= 64; x++) {
        if (!mine(x, z)) continue;
        double r = Math.hypot(x, z), h = tread(r), lane = lane(x, z), a = degrees(x, z), turn = Math.PI / 180 * r;
        int y = (int) h;
        for (int k = 0; k < y; k++) set(x, k, z, STONE);
        if (h > y) {
          set(x, y, z, QUARTZ.full);
          set(x, y + 1, z, QUARTZ.low);
          continue;
        }
        int ring = (int) ((r - 46) / 4);
        boolean joint = Math.abs(off(a + (ring % 2) * 5.625, 11.25)) * turn < 0.5;
        set(x, y, z, lane < 4 ? lane >= 3 ? QUARTZ.full : ROSE : joint ? QUARTZ.full : STONE);
      }
  }

  // ---------------------------------------------------------------- arcades

  /** Lit water behind the arcades, and a tall lit window in the outer arch of the channel. */
  private static void water() {
    for (int z = -56; z <= 56; z++)
      for (int x = -70; x <= -40; x++) {
        double r = Math.hypot(x, z), w = Math.abs(west(x, z));
        if (w < 15 || w > LAST + 0.6 || r < 62.2 || r > 67) continue;
        if (r < 63 || w > LAST - 0.6 || w < 16) {
          if (r < 65) set(x, 5, z, QUARTZ.full);
        } else if (empty(x, 5, z) || get(x, 5, z).equals(WATER)) {
          boolean screen = r > 65.4 && w > 28, fall = r > 65 && w < 28;
          if (screen) {
            for (int y = 4; y < 18; y++)
              set(x, y, z, r > 66.2 ? y % 3 == 1 ? SEA : Block.PRISMARINE_BRICKS : Math.abs(off(w - 33.75, 3.4)) < 0.45 ? GREEN.full : y % 6 == 5 ? VERDIGRIS : GLASS);
          } else if (fall) {
            for (int y = 5; y < 18; y++) set(x, y, z, r < 66 ? FALL : y % 3 == 0 ? Block.PRISMARINE_BRICKS : SEA);
          } else {
            set(x, 4, z, chance(x, 5, z) < 0.3 ? SEA : Block.PRISMARINE_BRICKS);
            set(x, 5, z, WATER);
          }
        }
      }
  }

  /** Turns water that would run out into its stone rim. */
  private static void seal() {
    for (int z = -64; z <= 64; z++)
      for (int x = -72; x <= -30; x++)
        if (get(x, 5, z).equals(WATER)) for (int d = 0; d < 4; d++) if (empty(x + DX[d], 5, z + DZ[d])) set(x + DX[d], 5, z + DZ[d], QUARTZ.full);
  }

  private static void arcade(int side) {
    for (int z = 14; z <= 46; z++)
      for (int x = -64; x <= -40; x++) {
        double r = Math.hypot(x, z), w = Math.abs(west(x, z)), turn = Math.PI / 180 * 61;
        if (w < 14.6 || w > LAST || r < 58 || r > 62.7) continue;
        double t = (w - FIRST) / BAY, g = Math.abs(t - Math.rint(t)) * BAY * turn, m = Math.abs(t - Math.floor(t) - 0.5) * BAY * turn;
        int zz = -side * z;
        boolean pier = g < 0.8, shut = t < 0;
        if (m < 0.6 && !shut && r >= 60 && r < 61) set(x, 4, zz, SEA);
        for (int y = 5; y <= 30; y++) {
          Block b = null;
          if (pier && r >= 58.6 && r < 62.4) {
            b = y <= 6 || y == 21 ? QUARTZ.full : y == 20 ? BRONZE.full : r < 59.6 ? QPILLAR : ASHLAR.full;
          } else if (g < 1.6 && r >= 58.5 && r < 62.7 && y == 5) b = QUARTZ.full;
          else if (shut && r >= 59.6 && r < 62) b = y <= 6 || y == 21 ? QUARTZ.full : y == 20 ? BRONZE.full : STONE;
          if (y > 20 && !shut && !pier && r >= 59.6 && r < 62) {
            double arch = m >= 2.3 ? 0 : 21 + 3.4 * Math.sqrt(1 - m * m / 5.29);
            if (y > arch) b = y < arch + 1.1 ? QUARTZ.full : STONE;
          }
          if (y > 25) {
            boolean lip = r >= 58.6 && r < 62.7;
            b = y == 26 && lip ? BRONZE.full : y == 27 && lip ? QUARTZ.full : y == 28 && r >= 58.6 && r < 59.6 ? QUARTZ.full : y == 29 && r >= 58.6 && r < 59.6 && Math.abs(off(w, 1.875)) < 0.5 ? GREEN.full : null;
          }
          if (b != null) set(x, y, zz, b);
          if (b != null && y == 5) set(x, 4, zz, QUARTZ.full); // no gap over a low step
        }
        // banners in every other bay
        int bay = (int) Math.floor(t);
        if (bay % 2 == 0 && bay >= 0 && m < 1.6 && r >= 60 && r < 61)
          for (int y = 9; y <= 22; y++) {
            boolean edge = m > 0.6;
            if (y == 9 && edge) continue;
            set(x, y, zz, y == 22 ? BRONZE.full : y == 21 || y == 10 && edge || y == 9 ? GOLD : edge || y > 14 ? BLUE : SKYBLUE);
          }
      }
    turret(side);
    for (int bay = 0; bay < 4; bay += 2) {
      double a = Math.toRadians(180 + side * (FIRST + (bay + 0.5) * BAY)), x = 59.2 * Math.cos(a), z = 59.2 * Math.sin(a);
      PROPS.add(new Prop("cog", side > 0 ? "turn" : "turn_back", x + 0.5, 17.5, z + 0.5, off(Math.toDegrees(a) + 90, 360), 0.5f));
    }
  }

  /** The round turret that ends an arcade beside the avenue. */
  private static void turret(int side) {
    double a = Math.toRadians(180 + side * (LAST - 1));
    int cx = (int) Math.round(61.4 * Math.cos(a)), cz = (int) Math.round(61.4 * Math.sin(a));
    for (int z = -3; z <= 3; z++)
      for (int x = -3; x <= 3; x++) {
        double q = Math.hypot(x, z);
        boolean axis = x == 0 || z == 0, corner = Math.abs(x) == Math.abs(z);
        for (int y = 5; y <= 28; y++) {
          boolean band = y <= 6 || y == 21 || y == 28, slot = axis && (y > 8 && y < 18 || y > 22 && y < 26);
          if (q > (band || y == 27 ? 2.9 : 2.3)) continue;
          if (y == 5) set(cx + x, 4, cz + z, QUARTZ.full);
          set(cx + x, y, cz + z, y == 27 || y == 20 ? BRONZE.full : band ? QUARTZ.full : slot ? q > 1.5 ? GLASS : SEA : corner ? QPILLAR : axis ? QUARTZ.full : STONE);
        }
        for (int k = 0; k < 4; k++) if (q < 2.4 - k * k * 0.22) set(cx + x, 29 + k, cz + z, axis ? TEAL.full : GREEN.full);
      }
    set(cx, 33, cz, GOLD);
    set(cx, 34, cz, ROD);
  }

  // ---------------------------------------------------------------- the round portal

  private static final int SPRING = 18, GEAR = 20;

  private static void portal() {
    for (int z = -16; z <= 16; z++)
      for (int x = -63; x <= -58; x++)
        for (int y = 4; y <= 34; y++) {
          int c = Math.abs(z), depth = -58 - x;
          double up = y - SPRING, q = Math.hypot(c, up), e = up > 0 ? q : c;
          double t = Math.toDegrees(Math.atan2(up, c));
          if (y == 4) {
            if (depth > 0 || c > 10) set(x, y, z, QUARTZ.full); // the low step goes on before the doors
            continue;
          }
          double outer = up > 0 ? 14.4 + (Math.abs(off(t, 15)) < 3.6 ? 1.2 : 0) : 14.4;
          boolean wall = y <= 27 && c <= 14;
          if (e < 10.4) {
            Block b = inside(c, y, depth);
            if (b != null) set(x, y, z, b);
            continue;
          }
          if (e > outer && !wall || depth > 4 && Math.hypot(x, z) > 63.7) continue;
          Block b;
          if (depth == 0) {
            if (e < 13 || e > outer) continue;
            b = e > 14.4 ? GREEN.full : y % 6 == 2 && up <= 0 ? BRONZE.full : QUARTZ.full;
          } else if (depth == 1) {
            if (e < 12) continue;
            b = e > 14.4 ? up > 0 && q < outer ? GREEN.full : STONE : e < 13 ? ROSE : QUARTZ.full;
          } else if (depth == 2) {
            if (e < 11) continue;
            b = e < 12 ? GOLD : ASHLAR.full;
          } else b = e < 11.3 ? QUARTZ.full : ASHLAR.full;
          set(x, y, z, b);
        }
    PROPS.add(new Prop("greatcog", "turn", -60.9, GEAR + 0.5, 0.5, YAW[EAST], 1.7f));
    PROPS.add(new Prop("clock", "turn", -59.4, GEAR + 0.5, 0.5, YAW[EAST], 1.15f));
    // the finial
    box(-60, 33, -1, -59, 33, 1, QUARTZ.full);
    box(-60, 34, 0, -59, 35, 0, GOLD);
    set(-60, 36, 0, ROD);
  }

  /** What fills the arch: teal glass round the gear, a lintel, and three doors below it. */
  private static Block inside(int c, int y, int depth) {
    if (y >= 12) {
      if (depth == 4) return GLASS;
      return depth == 5 ? Math.hypot(c, y - GEAR) < 9.6 ? SEA : Block.PRISMARINE_BRICKS : null;
    }
    if (y >= 10) return depth < 2 ? null : depth == 2 ? y == 11 ? QUARTZ.full : BRONZE.full : ASHLAR.full;
    boolean post = c == 3 || c == 4 || c >= 9;
    if (post) return depth < 2 ? null : depth == 2 ? c == 4 || c == 9 ? QPILLAR : null : ASHLAR.full;
    if (depth < 4) return null;
    if (depth == 5) return y % 3 == 1 ? WARM : ROSE;
    if (c <= 2) return c == 0 ? GOLD : y == 9 && c == 2 ? QUARTZ.full : VERDIGRIS;
    return y == 9 && (c == 5 || c == 8) ? QUARTZ.full : y == 7 ? GREEN.full : GLASS;
  }

  // ---------------------------------------------------------------- the terrace

  private static final double T0 = 232.5, T1 = 307.5, S0 = 241, S1 = 262, RISE = 1.4;
  private static final int FLOOR = 10, BANK = 12;

  /** Where the wall of the terrace stands: further back behind the stair. */
  private static double front(double a) {
    return a < 270 ? 56 : 52.4;
  }

  private static boolean onTerrace(double x, double z) {
    double r = Math.hypot(x, z), a = degrees(x, z);
    if (r >= BACK || a < T0 || a > T1) return false;
    return Math.abs(x) <= 7 && z <= -52 || r >= front(a) && r >= 52;
  }

  private static boolean onStair(double x, double z) {
    double r = Math.hypot(x, z), a = degrees(x, z);
    return a >= S0 && r >= 52 && r < 56 && x < -7;
  }

  private static double stair(double a) {
    return Math.min(FLOOR, 2.5 + 0.5 * Math.floor((a - S0) / RISE));
  }

  private static boolean passage(double x, double z) {
    return Math.abs(x) <= 3 && z <= -52;
  }

  private static void terrace(List<int[]> posts) {
    for (int z = -64; z <= -28; z++)
      for (int x = -52; x <= 52; x++) {
        double r = Math.hypot(x, z), a = degrees(x, z), turn = Math.PI / 180 * r;
        if (r >= BACK || a < T0 || a > T1) continue;
        if (onStair(x, z)) {
          double h = Math.max(stair(a), tread(r));
          boolean rail = r < 53;
          int y = (int) h;
          for (int k = (int) tread(r) + (rail ? 0 : 1); k <= y; k++) set(x, k, z, rail ? ASHLAR.full : STONE);
          if (rail) {
            set(x, y, z, QUARTZ.full);
            set(x, y + 1, z, QUARTZ.full);
            if (h > y) set(x, y + 2, z, QUARTZ.low);
          } else {
            set(x, y, z, QUARTZ.full);
            if (h > y) set(x, y + 1, z, QUARTZ.low);
          }
          continue;
        }
        if (!onTerrace(x, z)) continue;
        double in = r - front(a), end = Math.min(a - T0, T1 - a) * turn, face = Math.min(in, end);
        boolean gate = Math.abs(x) <= 7, bank = r >= 59.4 && end >= 1;
        if (gate) face = 9;
        for (int k = 1; k < FLOOR; k++) set(x, k, z, STONE);
        set(x, FLOOR, z, face < 1 || r > 58.4 ? QUARTZ.full : Math.abs(off(a, 5.625)) * turn < 0.5 ? QUARTZ.full : STONE);
        if (bank) {
          boolean edge = false;
          for (int d = 0; d < 4; d++) edge |= Math.hypot(x + DX[d], z + DZ[d]) >= BACK;
          for (int k = FLOOR; k <= BANK; k++) set(x, k, z, r < 60.4 || end < 2 || edge ? k == BANK ? QUARTZ.full : ASHLAR.full : k == BANK ? GRASS : STONE);
          if (r >= 60.4 && end >= 2 && r < 61.6) set(x, BANK + 1, z, chance(x, 9, z) < 0.3 ? BLOOM : HEDGE);
        }
        if (gate) continue;
        // the wall: piers, and between them round-headed windows with light behind
        double g = Math.abs(off(a - 270, BAY)) * turn, m = Math.abs(off(a - 270 + BAY / 2, BAY)) * turn;
        boolean low = a < 270, blind = low && a > S0;
        int sill = low ? 5 : 4;
        if (face < 1) {
          for (int k = 2; k < FLOOR; k++) set(x, k, z, k <= 3 && !low || k == 4 ? QUARTZ.full : g < 1 ? ASHLAR.full : STONE);
          set(x, FLOOR - 1, z, BRONZE.full);
        }
        if (in >= 0 && in < 2 && m < 1.6 && !blind && end > (low ? 2 : 3))
          for (int k = sill; k <= 8; k++) {
            if (k == 8 && m > 0.7) continue;
            set(x, k, z, in < 1 ? AIR : GLASS);
          }
        if (in >= 2 && in < 3 && m < 1.6 && !blind && end > (low ? 2 : 3)) for (int k = sill; k <= 8; k++) set(x, k, z, k % 2 == 1 ? SEA : Block.PRISMARINE_BRICKS);
        if (face < 1 && !(low && a > S1 - 1)) {
          set(x, FLOOR + 1, z, g < 0.8 ? QUARTZ.full : WALL);
          set(x, FLOOR + 2, z, QUARTZ.low);
          if (g < 0.8) posts.add(new int[] {x, FLOOR + 3, z});
        }
      }
  }

  /** The gate that lets the north avenue through the terrace. */
  private static void gate() {
    for (int z = -64; z <= -52; z++)
      for (int x = -7; x <= 7; x++) {
        double r = Math.hypot(x, z);
        if (r >= BACK) continue;
        int c = Math.abs(x), floor = (int) tread(r);
        if (c < 4) set(x, floor, z, c < 3 && tread(r) == floor ? ROSE : QUARTZ.full); // the avenue goes on through the gate
        for (int y = floor + 1; y <= FLOOR; y++) {
          double q = Math.hypot(c, Math.max(0, y - 5.3));
          if (q < 3.7) {
            set(x, y, z, tread(r) > floor && y == floor + 1 ? QUARTZ.low : AIR);
            continue;
          }
          if (z > -54) {
            Block b = q < 4.6 ? z == -52 ? GOLD : QUARTZ.full : y == FLOOR ? QUARTZ.full : c == 7 ? QPILLAR : q < 5.7 ? z == -52 ? QUARTZ.full : ASHLAR.full : ASHLAR.full;
            set(x, y, z, b);
          } else if (q < 4.6) set(x, y, z, z % 4 == 0 ? QUARTZ.full : ASHLAR.full);
        }
        if (z == -52) {
          set(x, FLOOR + 1, z, c == 7 || c == 3 ? QUARTZ.full : WALL);
          set(x, FLOOR + 2, z, QUARTZ.low);
        }
      }
    // a round gear over the gate, on the bank
    int cy = 19;
    for (int x = -9; x <= 9; x++)
      for (int y = BANK; y <= cy + 8; y++) {
        double q = Math.hypot(x, y - cy), edge = gearEdge(6.6, degrees(x, y - cy) / 30, 0.8);
        boolean foot = y <= 14 && Math.abs(x) <= 3;
        if (q >= edge && !foot || q < 4.4) continue;
        for (int z = -61; z <= -60; z++) set(x, y, z, foot && (q >= edge || y == BANK) ? QUARTZ.full : q > 6.4 ? GREEN.full : q < 5.4 ? GOLD : QUARTZ.full);
      }
    PROPS.add(new Prop("cog", "turn", 0.5, cy + 0.5, -60, YAW[SOUTH], 1.3f));
    for (int k = -1; k <= 1; k += 2) PROPS.add(new Prop("cog", k > 0 ? "turn" : "turn_back", 0.5 + k * 5.7, 8.6, -50.7, YAW[SOUTH], 0.5f));
  }

  // ---------------------------------------------------------------- planting and lamps

  private static void planting() {
    for (int k = -1; k <= 1; k += 2) {
      bed(180 + k * 22.5, 57, 3.6);
      bed(180 + k * 33.75, 57, 3.6);
      lamp(180 + k * 9.5, 56);
      lamp(180 + k * 28.1, 56);
      lamp(180 + k * 39, 56);
    }
    for (int i = 0; i < 9; i++) {
      double a = 236 + i * 8.5;
      if (Math.abs(a - 270) < 9) continue;
      tree(a, 61.4, 11 + i * 5 % 4);
    }
    lamp(237.5, 52.6);
    lamp(260, 51.75);
    lamp(280, 51.75);
    lamp(303, 51.45);
    bed(286.9, 50, 3.6);
    bed(298.1, 50, 3.6);
    bed(250, 50, 4.2);
    // flowers along the foot of the bank
    for (int z = -64; z <= -28; z++)
      for (int x = -52; x <= 52; x++) {
        double r = Math.hypot(x, z), a = degrees(x, z);
        if (r < 58.4 || r >= 59.4 || a < T0 + 2 || a > T1 - 2 || Math.abs(x) < 8) continue;
        set(x, FLOOR, z, GRASS);
        set(x, FLOOR + 1, z, Block.ALLIUM);
      }
  }

  private static void tree(double deg, double r, int h) {
    int x = (int) Math.round(r * Math.cos(Math.toRadians(deg))), z = (int) Math.round(r * Math.sin(Math.toRadians(deg)));
    int y = 20;
    while (y > 0 && empty(x, y, z)) y--;
    cypress(x, y + 1, z, h);
  }

  private static void lamp(double deg, double r) {
    double x = r * Math.cos(Math.toRadians(deg)), z = r * Math.sin(Math.toRadians(deg));
    PROPS.add(new Prop("lamp", "idle", x + 0.5, tread(r) + 1, z + 0.5, off(deg + 90, 360), 1.25f));
    OBSTACLES.add(new double[] {x + 0.5, z + 0.5, 0.8});
  }

  /** A stone trough of purple flowers that follows the steps. */
  private static void bed(double deg, double at, double half) {
    for (int z = -64; z <= 64; z++)
      for (int x = -64; x <= 0; x++) bedAt(x, z, deg, at, half);
    for (int z = -64; z <= 0; z++) for (int x = 1; x <= 64; x++) bedAt(x, z, deg, at, half);
  }

  private static void bedAt(int x, int z, double deg, double at, double half) {
    double r = Math.hypot(x, z), s = Math.abs(off(degrees(x, z) - deg, 360)) * Math.PI / 180 * r, d = Math.abs(r - at);
    if (d > 2 || s > half + 0.5) return;
    int y = (int) tread(at) + 1;
    boolean rim = d > 1 || s > half - 0.5;
    for (int k = (int) tread(r); k <= y; k++) set(x, k, z, QUARTZ.full);
    if (!rim) {
      set(x, y, z, GRASS);
      set(x, y + 1, z, s < 0.8 || s > half - 1.5 && chance(x, 4, z) < 0.3 ? HEDGE : Block.ALLIUM);
    }
  }

  // ---------------------------------------------------------------- where creatures can go

  private static final int M = 72;
  /** How far each place is from the nearest thing in the way, and the floor there (NaN outside the centre). */
  private static final float[] CLEAR = new float[4 * M * M], FLOORS = new float[4 * M * M];

  private static void measure() {
    boolean[] solid = new boolean[4 * M * M];
    for (int z = -M; z < M; z++)
      for (int x = -M; x < M; x++) {
        int i = (z + M) * 2 * M + x + M;
        FLOORS[i] = Float.NaN;
        if (!mine(x, z)) continue;
        double r = Math.hypot(x, z), h = tread(r);
        boolean high = !passage(x, z) && (onTerrace(x, z) || onStair(x, z));
        if (high) h = onStair(x, z) ? Math.max(h, stair(degrees(x, z))) : r >= 59.4 ? BANK : FLOOR;
        int y = (int) Math.ceil(h) + 1;
        if (!high && h % 1 != 0 && !get(x, y - 1, z).equals(QUARTZ.low)) h = y - 1; // a sill or rim fills the low step
        FLOORS[i] = (float) h;
        solid[i] = high || !empty(x, y, z) || !empty(x, y + 1, z);
      }
    for (int z = -M; z < M; z++)
      for (int x = -M; x < M; x++) {
        double best = 9;
        for (int k = Math.max(-M, z - 8); k < Math.min(M, z + 9); k++)
          for (int j = Math.max(-M, x - 8); j < Math.min(M, x + 9); j++)
            if (solid[(k + M) * 2 * M + j + M]) best = Math.min(best, Math.hypot(Math.max(0, Math.abs(j - x) - 0.5), Math.max(0, Math.abs(k - z) - 0.5)));
        CLEAR[(z + M) * 2 * M + x + M] = (float) best;
      }
  }

  private static int spot(double x, double z) {
    int i = (int) Math.floor(x) + M, k = (int) Math.floor(z) + M;
    return i < 0 || k < 0 || i >= 2 * M || k >= 2 * M ? -1 : k * 2 * M + i;
  }

  /** The floor where Centre has built, or NaN elsewhere. */
  static double height(double x, double z) {
    int i = spot(x, z);
    return i < 0 ? Double.NaN : FLOORS[i];
  }

  /** True where something Centre has built is in the way. The terrace and its stair count as in the way. */
  static boolean blocked(double x, double z, double room) {
    int i = spot(x, z);
    return i >= 0 && (CLEAR[i] == 0 || CLEAR[i] < room);
  }
}
