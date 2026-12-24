package showcase;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * The city before the attack: everybody strolls, stops to chat, naps or plays, alone or in twos. Each plan is worked
 * out ahead and always the same: a line of things to do, which nobody else's crosses. When the ground opens they
 * start, and then run to where they will fight.
 */
final class Citizens {
    /** One thing to do from a beat on: a clip, a step each tick, and a way to face. */
    record Act(int from, String clip, boolean once, double dx, double dz, double yaw) {}

    /** What a citizen does until the battle, and where it begins. */
    static final class Plan {
        double x, z;
        final List<Act> acts = new ArrayList<>();
        int next;
        /** How many ticks after the first it begins: see {@link Stage#LATE}. */
        int late;
        double yaw, dx, dz;
        private double endX, endZ;
        private final List<double[]> track = new ArrayList<>();
    }

    /** One who needs a plan: its size, its walking pace and its running one, and where it must be when the battle begins. */
    record Role(String name, double room, double walk, double run, double x, double z, double yaw) {}

    private static final int EVERY = 10, STEP = 7;
    private final int begin;
    private final Random random = new Random(77);
    private final List<double[][]> taken = new ArrayList<>();

    Citizens(int begin) { this.begin = begin; }

    /** The wave of alarm comes in from the street in the east, where it breaks loose. */
    static int alarm(double x, double z) { return Street.STRUCK + 34 + (int) (Math.hypot(x - 62, z) * 0.9); }

    /** A plan for each of a party of one or two, side by side. */
    List<Plan> plan(List<Role> party) {
        double walk = party.stream().mapToDouble(Role::walk).min().orElseThrow(), run = party.stream().mapToDouble(Role::run).min().orElseThrow();
        double midX = party.stream().mapToDouble(Role::x).average().orElseThrow(), midZ = party.stream().mapToDouble(Role::z).average().orElseThrow();
        List<Plan> best = null;
        for (int tries = 0; tries < 260; tries++) {
            // The further it is from where it must fight, the harder it has to run.
            double most = Math.min(17, run * 62);
            double[] home = around(midX, midZ, most * Math.min(1, 0.55 + tries / 200.0));
            if (!free(home[0], home[1], party.getFirst().room + 0.8)) continue;
            List<Plan> plans = write(party, home, walk, most, midX, midZ);
            if (plans == null) continue;
            if (best == null) best = plans;
            if (clear(plans, party, tries < 200 ? 1 : 0.6)) { best = plans; break; }
        }
        if (best == null) best = write(party, new double[]{midX, midZ}, 0, 0, midX, midZ);
        for (int i = 0; i < best.size(); i++) taken.add(track(best.get(i), party.get(i).room));
        return best;
    }

    private double[] around(double x, double z, double most) {
        double angle = random.nextDouble() * Math.PI * 2, out = most * Math.sqrt(random.nextDouble());
        return new double[]{x + Math.cos(angle) * out, z + Math.sin(angle) * out};
    }

    /** Not in anybody's kiosk, not under the monument, nor in the Boilermaw's way. */
    static boolean free(double x, double z, double room) {
        double far = Math.hypot(x, z);
        return far > 6.5 + room && far < 57 - room && !(x > -37 && x < -9 && Math.abs(z) < 5 + room) && !City.blocked(x, z, room);
    }

    private static boolean path(double x, double z, double tx, double tz, double room) {
        double far = Math.hypot(tx - x, tz - z);
        for (double d = 0; d <= far; d += 1) if (!free(x + (tx - x) * d / far, z + (tz - z) * d / far, room)) return false;
        return true;
    }

    /** Beats on which clips begin are few, so that those who do the same share their animation. */
    private static int shared(int beat) { return Math.floorDiv(beat, STEP) * STEP; }

    private List<Plan> write(List<Role> party, double[] home, double walk, double most, double midX, double midZ) {
        int size = party.size();
        double gap = size == 1 ? 0 : party.getFirst().room + party.get(1).room + 0.25, angle = random.nextDouble() * Math.PI * 2;
        var plans = new ArrayList<Plan>();
        double x = home[0], z = home[1];
        for (int i = 0; i < size; i++) {
            var plan = new Plan();
            double side = size == 1 ? 0 : i == 0 ? -0.5 : 0.5;
            plan.x = plan.endX = x + Math.cos(angle) * gap * side; plan.z = plan.endZ = z + Math.sin(angle) * gap * side;
            plans.add(plan);
        }
        int stop = alarm(x, z), beat = begin;
        boolean walking = random.nextDouble() < 0.55 && walk > 0;
        while (beat < stop - 12) {
            if (walking) {
                double[] to = null;
                for (int i = 0; i < 24 && to == null; i++) {
                    double way = random.nextDouble() * Math.PI * 2, far = walk * (60 + random.nextInt(90));
                    double tx = x + Math.cos(way) * far, tz = z + Math.sin(way) * far;
                    if (Math.hypot(tx - midX, tz - midZ) < most && path(x, z, tx, tz, party.getFirst().room + gap / 2 + 0.3)) to = new double[]{tx, tz};
                }
                if (to != null) {
                    double far = Math.hypot(to[0] - x, to[1] - z), dx = (to[0] - x) / far * walk, dz = (to[1] - z) / far * walk;
                    int ticks = Math.min((int) Math.round(far / walk / STEP) * STEP, stop - beat);
                    for (Plan plan : plans) { plan.acts.add(new Act(beat, "walk", false, dx, dz, yaw(dx, dz))); plan.endX += dx * ticks; plan.endZ += dz * ticks; }
                    x += dx * ticks; z += dz * ticks; beat += ticks;
                }
                walking = false;
                if (to != null) continue;
            }
            // The ticktick chases its own tail: always to the end of a round.
            int ticks = party.getFirst().name.equals("ticktick") ? 84 + random.nextInt(2) * 77 : shared(70 + random.nextInt(110));
            for (int i = 0; i < size; i++) {
                Plan plan = plans.get(i), other = plans.get(size - 1 - i);
                double face = size == 2 ? yaw(other.endX - plan.endX, other.endZ - plan.endZ) : random.nextDouble() * 360;
                // In a conversation one begins while the other listens.
                if (i == 1) plan.acts.add(new Act(beat, "idle", false, 0, 0, face));
                plan.acts.add(new Act(beat + i * STEP * 5, pastime(party.get(i).name, size), false, 0, 0, face));
            }
            beat += Math.min(ticks, stop - beat);
            walking = walk > 0;
        }
        for (int i = 0; i < size; i++) {
            Plan plan = plans.get(i);
            Role role = party.get(i);
            plan.acts.removeIf(act -> act.from >= stop - 4);
            int start = stop + random.nextInt(3) * 3, go = start + 30 + random.nextInt(4) * 3;
            plan.acts.add(new Act(start, "alarm", true, 0, 0, yaw(-plan.endX, -plan.endZ)));
            double dx = role.x - plan.endX, dz = role.z - plan.endZ, far = Math.hypot(dx, dz);
            int ticks = (int) Math.ceil(far / role.run);
            if (go + ticks > -4) ticks = Math.max(1, -4 - go);
            if (far > 0.4) plan.acts.add(new Act(go, "run", false, dx / ticks, dz / ticks, yaw(dx, dz)));
            await(plan, role, go + ticks);
        }
        return plans;
    }

    /** Busy in one place until the alarm: at a workbench, or at a café. */
    Plan post(Role role, double x, double z, double yaw, String clip) {
        var plan = new Plan();
        plan.x = plan.endX = x; plan.z = plan.endZ = z;
        plan.acts.add(new Act(begin, clip, false, 0, 0, yaw));
        int stop = alarm(x, z), go = stop + 30, ticks = (int) Math.ceil(Math.hypot(role.x - x, role.z - z) / role.run);
        plan.acts.add(new Act(stop, "alarm", true, 0, 0, yaw(-x, -z)));
        plan.acts.add(new Act(go, "run", false, (role.x - x) / ticks, (role.z - z) / ticks, yaw(role.x - x, role.z - z)));
        await(plan, role, go + ticks);
        taken.add(track(plan, role.room));
        return plan;
    }

    /**
     * On the steps until the battle, and never at rest: out of breath they turn round, pace up and down, look out and
     * raise their guard. They start as the square shakes, and again at the sword in the hole; and as the dead come up
     * they shout themselves ready.
     */
    private void await(Plan plan, Role role, int from) {
        plan.acts.add(new Act(from, "idle", false, 0, 0, role.yaw));
        boolean soldier = role.name.equals("tinguard");
        double far = Math.hypot(role.x, role.z);
        int late = (int) (far * 0.25);
        int[] scares = {Stage.RISE - 100, Stage.RISE + 9, Stage.RISE + 62};
        int beat = shared(from) + STEP * (1 + random.nextInt(2)), cry = shared(Stage.RISE + 138 + random.nextInt(70));
        for (int scare : scares) {
            int at = shared(scare + late + random.nextInt(12));
            if (at < beat) continue;
            beat = restless(plan, role, beat, at, soldier);
            plan.acts.add(new Act(at, "alarm", true, 0, 0, role.yaw));
            beat = at + STEP * 6;
        }
        restless(plan, role, beat, cry, soldier);
        if (soldier && random.nextBoolean()) {
            plan.acts.add(new Act(cry, "ready", true, 0, 0, role.yaw));
            plan.acts.add(new Act(cry + STEP * 4, "stance", false, 0, 0, role.yaw));
        } else plan.acts.add(new Act(cry, "cheer", false, 0, 0, role.yaw));
    }

    /** Fills the time up to a beat, and is back in its place by then. */
    private int restless(Plan plan, Role role, int beat, int until, boolean soldier) {
        while (until - beat >= STEP * 5) {
            int left = until - beat;
            double mood = random.nextDouble();
            int there = STEP * (3 + random.nextInt(3));
            if (mood < 0.5 && role.walk > 0 && left >= there * 2 + STEP) {
                double way = random.nextBoolean() ? 1 : -1, far = Math.max(1, Math.hypot(role.x, role.z));
                double dx = -role.z / far * way * role.walk, dz = role.x / far * way * role.walk;
                if (path(role.x, role.z, role.x + dx * there, role.z + dz * there, role.room * 0.6)) {
                    plan.acts.add(new Act(beat, "walk", false, dx, dz, yaw(dx, dz)));
                    plan.acts.add(new Act(beat + there, "walk", false, -dx, -dz, yaw(-dx, -dz)));
                    plan.acts.add(new Act(beat + there * 2, soldier ? "stance" : "idle", false, 0, 0, role.yaw));
                    beat += there * 2 + STEP * (1 + random.nextInt(3));
                    continue;
                }
            }
            double side = role.yaw + (random.nextDouble() - 0.5) * 70;
            if (soldier && left >= STEP * 8 && mood < 0.8) { plan.acts.add(new Act(beat, "look", true, 0, 0, side)); beat += STEP * 8; }
            else if (soldier) { plan.acts.add(new Act(beat, "stance", false, 0, 0, side)); beat += STEP * (5 + random.nextInt(4)); }
            else { plan.acts.add(new Act(beat, "alarm", true, 0, 0, side)); beat += STEP * (6 + random.nextInt(3)); }
        }
        return beat;
    }

    private String pastime(String name, int size) {
        return switch (name) {
            case "tinguard" -> size == 2 ? "chat" : random.nextDouble() < 0.6 ? "sweep" : "idle";
            case "ticktick" -> random.nextDouble() < 0.7 ? "life" : "sleep";
            case "brassclaw" -> random.nextDouble() < 0.5 ? "life" : random.nextDouble() < 0.7 ? "nibble" : "idle";
            default -> "idle";
        };
    }

    static double yaw(double dx, double dz) { return Math.toDegrees(Math.atan2(-dx, dz)); }

    /** Where it is every so often until the battle. */
    private double[][] track(Plan plan, double room) {
        int count = -begin / EVERY;
        var track = new double[count + 1][];
        double x = plan.x, z = plan.z, dx = 0, dz = 0;
        int next = 0;
        for (int beat = begin, i = 0; beat < 0; beat++) {
            while (next < plan.acts.size() && plan.acts.get(next).from <= beat) { dx = plan.acts.get(next).dx; dz = plan.acts.get(next).dz; next++; }
            if ((beat - begin) % EVERY == 0) track[i++] = new double[]{x, z, room};
            x += dx; z += dz;
        }
        track[count] = new double[]{x, z, room};
        return track;
    }

    private boolean clear(List<Plan> plans, List<Role> party, double care) {
        for (int i = 0; i < plans.size(); i++) {
            double[][] mine = track(plans.get(i), party.get(i).room);
            for (double[][] other : taken)
                for (int t = 0; t < mine.length - 5; t++)   // in the scramble at the end nobody minds
                    if (Math.hypot(mine[t][0] - other[t][0], mine[t][1] - other[t][1]) < (mine[t][2] + other[t][2] + 0.3) * care) return false;
        }
        return true;
    }
}
