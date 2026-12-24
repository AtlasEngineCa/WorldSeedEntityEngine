package showcase;

import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.instance.Instance;
import ca.atlasengine.multipart.GenericModel;
import ca.atlasengine.multipart.animations.AnimationHandler;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Random;
import java.util.function.Consumer;

/**
 * The two armies of the battle: the Boilermaw's clockwork against the Gravewarden's dead.
 * Every machine has an opponent. They charge, trade blows, are knocked back, and when one falls the
 * next runs up from behind. Seeded and restarted with the film, so it is the same fight every time.
 */
final class StageArmy {
    /** One kind of soldier: its model, its clips and how it fights. Times are in ticks. */
    private record Kind(String model, float scale, double yawOffset, String idle, String run, String[] attacks, int[] hits,
                        String death, String deadLoop, int rise, int bodyTicks, double reach, double speed, int pause, double weight) {
        double width() { return Stage.width(model, scale); }
    }

    private static final Kind
            // Clockwork: a swarm of wind-up beetles, tin soldiers, and crabs the size of a cart.
            TICKTICK = kind("ticktick", 1.25f, 17, 0.95, 0.2, 14, 1),
            TINGUARD = kind("tinguard", 0.95f, 15, 1.15, 0.165, 18, 0.8),
            BRASSCLAW = kind("brassclaw", 1.5f, 17, 2.2, 0.2, 26, 0.35),
            // The Gravewarden's dead: hounds, shield bearers, and the ringers of the bell.
            HOUND = kind("marrowhound", 1.25f, 13, 1.3, 0.3, 14, 1),
            BONEGUARD = kind("boneguard", 1.15f, 12, 1.15, 0.2, 18, 0.8),
            TOLLKEEPER = kind("tollkeeper", 1.5f, 19, 2.2, 0.19, 26, 0.35);

    private static Kind kind(String name, float scale, int hit, double reach, double speed, int pause, double weight) {
        return new Kind(name + ".bbmodel", scale, 0, "idle", name.equals("ticktick") ? "walk" : "run",
                new String[]{"attack"}, new int[]{hit}, "death", "dead", switch (name) { case "marrowhound", "boneguard" -> 31; case "tollkeeper" -> 41; default -> 0; }, weight < 0.5 ? 80 : 52, reach, speed, pause, weight);
    }

    interface Spawner { Stage.Actor spawn(String model, String animation, double x, double y, double z, double yaw, float scale); }

    private static final int BLEND = 4;
    /** Walking pace, as a part of the running one. */
    private static final double STROLL = 0.4;
    /** One steady stretch of a run-up. */
    private record Leg(String clip, int ticks, double x, double y, double z) {}
    /** Pairs fighting around the staged core, over the rest of the floor and up the terraces. */
    static final int EXTRA = 30;
    private static final Kind[][] PAIRS = {{TICKTICK, HOUND}, {TINGUARD, BONEGUARD}, {TICKTICK, BONEGUARD}, {TINGUARD, HOUND}, {BRASSCLAW, TOLLKEEPER}};
    private record Spot(Kind machine, Kind foe, double x, double z, double room) {}
    /** So far from the middle there may be fighting. */
    static final double PLAZA = 52;
    private static final List<Spot> CORE = core(), CROWD = crowd();
    /** How far out the fighting reaches. */
    static final double REACH = CROWD.stream().mapToDouble(s -> Math.hypot(s.x, s.z)).max().orElse(38);

    /** How many of a model the armies need at once, for the pack's instance limits. */
    static int count(String model) {
        int core = 0, crowd = 0;
        for (Spot s : CORE) core += (s.machine.model.equals(model) ? 1 : 0) + (s.foe.model.equals(model) ? 1 : 0);
        for (Spot s : CROWD) crowd += (s.machine.model.equals(model) ? 1 : 0) + (s.foe.model.equals(model) ? 1 : 0);
        return core + 6 + crowd + Street.count(model);
    }

    /** The staged heart of the battle. The two boss fighters keep the middle, |z| < 7; a wing rages on either side. */
    private static List<Spot> core() {
        var spots = new ArrayList<Spot>();
        for (int side = -1; side <= 1; side += 2) {
            for (int i = 0; i < 9; i++)
                spots.add(new Spot(i % 3 == 1 ? TINGUARD : TICKTICK, i % 3 == 2 ? BONEGUARD : HOUND, -1.5 + 3.5 * Math.sin(i * 2.1 + side), side * (8.5 + i * 1.7), 2));
            for (int i = 0; i < 6; i++)
                spots.add(new Spot(TINGUARD, BONEGUARD, i % 2 == 0 ? 8.5 + i * 0.5 : -8.5 - i * 0.6, side * (10 + i * 2.3), 2.8));
            if (side > 0) spots.add(new Spot(BRASSCLAW, TOLLKEEPER, 3, 28, 5.5));   // the champions have the other corner
        }
        // Those that broke through, behind the Boilermaw.
        for (int side = -1; side <= 1; side += 2) spots.add(new Spot(TINGUARD, BONEGUARD, -26, side * 17, 2.8));
        for (int i = 0; i < 4; i++) spots.add(new Spot(i % 2 == 0 ? TICKTICK : TINGUARD, HOUND, -25 - i % 2 * 4, (i < 2 ? -1 : 1) * (8 + i % 2 * 4), 2));
        return spots;
    }

    /** Everyone else, thrown down at random (always the same way) wherever there is room. */
    private static List<Spot> crowd() {
        var random = new Random(26);
        var spots = new ArrayList<Spot>();
        double reach = 34, tight = 1;
        for (int tries = 0; spots.size() < EXTRA; tries++) {
            if (tries == 1500) {   // full: spread further out, then stand closer together
                tries = 0;
                if (reach < PLAZA) reach += 1; else if ((tight -= 0.05) < 0.6) break;
            }
            double roll = random.nextDouble();
            int pair = spots.size() % 24 == 12 ? 4 : roll < 0.36 ? 0 : roll < 0.7 ? 1 : roll < 0.85 ? 2 : 3;
            double room = (pair == 4 ? 5.5 : pair == 1 ? 2.3 : 2) * tight;
            double out = reach * Math.sqrt(random.nextDouble()), angle = random.nextDouble() * Math.PI * 2;
            double x = Math.cos(angle) * out, z = Math.sin(angle) * out;
            if (Stage.reserved(x, z, room)) continue;
            boolean clear = true;
            for (List<Spot> taken : List.of(CORE, spots))
                for (Spot s : taken) clear &= Math.hypot((s.x - x) / 1.4, s.z - z) > s.room + room;   // a pair stands along X
            if (clear) spots.add(new Spot(PAIRS[pair][0], PAIRS[pair][1], x, z, room));
        }
        return spots;
    }

    /** The victory animation every creature has. */
    static final String CHEER = "cheer";

    /** Where soldiers wait out of sight: under the floor. */
    private static final double HIDDEN = -24;

    private final class Soldier {
        final Kind kind;
        final boolean machine;
        final GenericModel model;
        final AnimationHandler animations;
        double x, y, z, vx, vy, vz, yaw;
        /** Height of the ground underfoot, climbed a little at a time on the terraces. */
        double floor;
        /** A run-up: the same step every tick, so the whole of it is sent once. */
        double runX, runY, runZ;
        int running;
        boolean returning;
        String loop;
        int loopStart;
        /** The opening charge: it stands until one beat, walks until the next, then runs at its own pace. */
        int walkAt, runAt;
        double pace = 1;
        /** What is left of a run-up that begins at a walk. */
        final Deque<Leg> legs = new ArrayDeque<>();
        boolean charging;
        boolean hidden = true, down;
        int fellAt;

        Soldier(Kind kind, boolean machine, Spawner spawner) {
            this.kind = kind;
            this.machine = machine;
            Stage.Actor actor = spawner.spawn(kind.model, kind.idle, 0, HIDDEN, 0, 0, kind.scale);
            model = actor.model();
            animations = actor.animations();
            loop = kind.idle;
            y = HIDDEN;
        }

        /** The beat the ground opens for it; until then it is under it, and for a while after it is climbing out. */
        int wakes = -100_000;
        boolean rising() { return kind.rise > 0 && clock < wakes + kind.rise; }
        /** Nobody sees it, so its clip holds still: a paused model sends nothing and costs no curve. It begins again with {@link #repeat}, but not before it wakes. */
        boolean still;
        private void pause() {
            if (!still) Stage.sleep(animations, kind.idle);
            still = true; loop = "paused";
        }
        /** While it is given its place it does not stir. */
        void doze() { pause(); wakes = 1_000_000; }
        void sleep(int until) {
            wakes = until;
            if (kind.rise > 0 && until > clock) pause();
            apply();
        }
        void wake() {
            if (kind.rise == 0 || clock != wakes || hidden || down) return;
            if (still) { still = false; loop = kind.idle; Stage.since(animations, loop, clock); }
            animations.playOnce("rise", 0, null);
        }

        void place(double x, double z, double yaw) {
            this.x = x; this.z = z; this.yaw = yaw; y = vx = vy = vz = 0;
            hidden = down = false;
            running = 0; returning = false;
            floor = Stage.height(x, z);
            repeat(kind.run);
            model.setGlobalRotation(yaw + kind.yawOffset);
            apply();
        }

        /** Its own start, pace and gait for the charge, so that no two legs move together. */
        void charge(Random random) {
            walkAt = random.nextInt(11);
            runAt = walkAt + 3 + random.nextInt(15);
            pace = 0.82 + random.nextDouble() * 0.42;
            loop = null;
            repeat(kind.idle);
        }

        void hide() {
            legs.clear(); charging = false; walkAt = runAt = 0; pace = 1;
            wakes = -100_000;
            hidden = true; down = false; floor = 0; y = HIDDEN; vx = vy = vz = 0;
            pause();
            apply();
        }

        void repeat(String clip) {
            if (clip.equals(loop) || still && clock < wakes) return;
            still = false;
            loop = clip;
            loopStart = clock;
            animations.playRepeat(clip, kind.weight < 0.5 ? 6 : BLEND);
        }

        boolean standing() { return !hidden && !down && !rising() && y <= 0.01 && Math.hypot(vx, vz) < 0.08; }

        /** Walks towards a place at its own pace; true once there. */
        boolean walk(double tx, double tz) {
            double dx = tx - x, dz = tz - z, distance = Math.hypot(dx, dz);
            if (clock < walkAt) return false;
            boolean strolling = clock < runAt;
            double step = Math.min(distance, kind.speed * pace * (strolling ? STROLL : distance > 2.5 ? 1 : 0.6));
            if (distance > 1e-3) { x += dx / distance * step; z += dz / distance * step; }
            repeat(distance <= 0.35 ? kind.idle : strolling ? "walk" : kind.run);
            return distance < 0.6;
        }

        void face(double tx, double tz) {
            double want = Math.toDegrees(Math.atan2(-(tx - x), tz - z));
            double off = ((want - yaw) % 360 + 540) % 360 - 180;
            if (Math.abs(off) < 3) return;
            yaw += Math.max(-18, Math.min(18, off));
            model.setGlobalRotation(yaw + kind.yawOffset);
        }

        /** Turns all the way at once, as it runs up. */
        void faceNow(double tx, double tz) {
            yaw = Math.toDegrees(Math.atan2(-(tx - x), tz - z));
            model.setGlobalRotation(yaw + kind.yawOffset);
        }

        /** Thrown by a blow from a point. */
        void thrown(double fromX, double fromZ, double out, double up) {
            double dx = x - fromX, dz = z - fromZ, length = Math.max(0.01, Math.hypot(dx, dz));
            vx = dx / length * out * kind.weight;
            vz = dz / length * out * kind.weight;
            vy = up * kind.weight;
            running = 0; returning = false;
            flash();
        }

        /** Red for a moment, when the client draws the blow rather than when the server deals it. */
        private void flash() {
            int lag = model.getVisualLagTicks();
            Stage.later(lag, () -> model.setState("hit"));
            Stage.later(lag + 5, () -> model.setState("normal"));
        }

        /** Its part in the staged heart of the battle, so close to the camera that all its particles are shown. */
        boolean near;

        /** A clip played once; the model brings its own particles. */
        void act(String clip, int blend) {
            animations.playOnce(clip, blend, null);
        }

        void flinch() { act("hit", 2); }

        void fall(int beat) {
            down = true;
            fellAt = beat;
            if (kind.death != null) act(kind.death, 2);
            if (kind.deadLoop != null) repeat(kind.deadLoop);
        }

        void physics() {
            if (hidden) return;
            x += vx; z += vz; y += vy;
            floor += Math.max(-0.3, Math.min(0.3, Stage.height(x, z) - floor));
            vy -= 0.075;
            if (y <= 0) { y = 0; vy = 0; vx *= 0.72; vz *= 0.72; }
            if (Math.hypot(vx, vz) < 0.01) vx = vz = 0;
        }

        void apply() { model.setPosition(new Pos(x, clock < wakes ? HIDDEN : 1 + floor + y, z)); }

        double height() { return kind.weight < 0.5 ? 2.4 : kind.weight == 1 ? 0.9 : 1.6; }
    }

    /** Two opponents and the ground they fight over. */
    private final class Lane {
        final double meetX, meetZ, phase;
        final Kind machineKind, foeKind;
        final long seed;
        Soldier machine, foe;
        Random random;
        /** Each has its own next swing and its own landing one, so they strike when they like, also both at once. */
        final int[] next = new int[2], strikeAt = new int[2], move = new int[2];
        /** Where they stand to each other, until one of them moves again. */
        int turnAt;
        double turn, midX, midZ, gap;

        Lane(Spot spot, long seed) {
            this(spot.machine, spot.foe, spot.x, spot.z, seed);
        }

        private Lane(Kind machineKind, Kind foeKind, double meetX, double meetZ, long seed) {
            this.machineKind = machineKind; this.foeKind = foeKind; this.meetX = meetX; this.meetZ = meetZ; this.seed = seed;
            phase = seed * 2.399;
        }

        void reset() {
            random = new Random(seed * 7919);
            next[0] = random.nextInt(9); next[1] = random.nextInt(9);
            strikeAt[0] = strikeAt[1] = -1;
            turnAt = 0;
            machine = take(machineKind); foe = take(foeKind);
            machine.doze(); foe.doze();
            // Neither in step nor in line; each arrives at the clash at its own moment.
            machine.place(meetX, meetZ, -90);
            foe.place(meetX, meetZ, 90);
            from(machine, meetX, meetZ, EDGE - Math.hypot(meetX, meetZ), random);
            // The dead come up where they will fight, a little further in.
            double in = Math.clamp(Math.hypot(meetX, meetZ) - 8.5, 0, 3.5), out = Math.atan2(meetZ, meetX);
            foe.x = meetX - Math.cos(out) * in; foe.z = meetZ - Math.sin(out) * in; foe.floor = Stage.height(foe.x, foe.z);
            machine.faceNow(meetX, meetZ); foe.faceNow(meetX, meetZ);
            machine.charge(random); foe.charge(random);
            foe.sleep(Stage.spawnBeat(foe.x, foe.z, seed));
        }

        void step(int beat) {
            if (beat >= turnAt) {   // somebody steps round, closes in or gives ground
                boolean first = turnAt == 0;
                turnAt = beat + 24 + random.nextInt(50);
                turn = Math.atan2(-meetZ, -meetX) + spread(random, first ? 0.6 : 1.25);   // the clockwork on the outside
                gap = Math.max(machineKind.reach, foeKind.reach) * (0.92 + random.nextDouble() * 0.4);
                midX = meetX + spread(random, 1.6); midZ = meetZ + spread(random, 0.8);
            }
            if (machine.standing()) machine.walk(midX - Math.cos(turn) * gap, midZ - Math.sin(turn) * gap);
            if (foe.standing()) foe.walk(midX + Math.cos(turn) * gap, midZ + Math.sin(turn) * gap);
            machine.face(foe.x, foe.z);
            foe.face(machine.x, machine.z);
            for (int side = 0; side < 2; side++) strike(side, beat);
        }

        private void strike(int side, int beat) {
            Soldier attacker = side == 0 ? machine : foe, victim = side == 0 ? foe : machine;
            double dx = victim.x - attacker.x, dz = victim.z - attacker.z, length = Math.max(0.01, Math.hypot(dx, dz));
            if (strikeAt[side] < 0) {
                if (beat < next[side] || !attacker.standing() || victim.down || victim.rising() || length > gap * 2 + 1.6) return;
                move[side] = random.nextInt(attacker.kind.attacks.length);
                attacker.act(attacker.kind.attacks[move[side]], BLEND);
                strikeAt[side] = beat + attacker.kind.hits[move[side]];
            } else if (strikeAt[side] == beat + 3 && attacker.standing()) {   // the lunge
                double leap = attacker.kind.weight == 1 ? 0.3 : 0.18;
                attacker.vx = dx / length * leap; attacker.vz = dz / length * leap;
                if (attacker.kind.weight == 1) attacker.vy = 0.2;
            } else if (strikeAt[side] == beat) {
                strikeAt[side] = -1;
                // Straight into another one, or a breather.
                next[side] = beat + (random.nextDouble() < 0.4 ? 8 + random.nextInt(8) : (int) (attacker.kind.pause * (0.6 + random.nextDouble() * 1.4)));
                if (attacker.down || victim.down || victim.hidden || victim.rising() || length > gap * 2 + 2.4) return;
                if (random.nextDouble() < 0.1) {   // it jumps clear
                    double way = random.nextBoolean() ? 0.3 : -0.3;
                    victim.vx = dx / length * 0.16 - dz / length * way; victim.vz = dz / length * 0.16 + dx / length * way; victim.vy = 0.2 * victim.kind.weight;
                    return;
                }
                Vec contact = new Vec((attacker.x + victim.x * 2) / 3, 1 + victim.floor + victim.height(), (attacker.z + victim.z * 2) / 3);
                double size = victim.kind.weight < 0.5 ? 2.2 : victim.kind.weight < 1 ? 1.4 : 1;
                boolean brass = side == 0;
                onScreen.accept(() -> StageEffects.clash(instance, brass, contact, size));
                boolean fatal = victim.kind.weight > 0.5 && random.nextDouble() < 0.27 && !pool(victim.kind).isEmpty();
                if (fatal && !victim.machine) victim.thrown(attacker.x, attacker.z, 0.3, 0);
                else victim.thrown(attacker.x, attacker.z, fatal ? 0.7 : 0.34 + random.nextDouble() * 0.3, fatal ? 0.5 : 0.12 + random.nextDouble() * 0.2);
                if (fatal) { replace(victim, beat); return; }
                // Too late to stop its own swing, or it is broken off.
                if (strikeAt[1 - side] >= 0 && strikeAt[1 - side] - beat < 6) return;
                strikeAt[1 - side] = -1;
                victim.flinch();
            }
        }

        /** One falls, and the next runs up from its own side. */
        void replace(Soldier fallen, int beat) {
            fallen.fall(beat);
            bodies.add(fallen);
            Soldier fresh = take(fallen.kind);
            if (fallen.machine) machine = fresh; else foe = fresh;
            double out = fallen.machine ? -9 - random.nextDouble() : 4.5 - random.nextDouble(), aside = random.nextGaussian();
            double way = Math.atan2(meetZ, meetX), away = -out;   // the living from outside, the dead from within
            fresh.place(meetX + Math.cos(way) * away - Math.sin(way) * aside, meetZ + Math.sin(way) * away + Math.cos(way) * aside, 0);
            fresh.faceNow(meetX, meetZ);
            if (!fallen.machine) fresh.sleep(beat + 3 + random.nextInt(8));   // the ground gives another one back
            strikeAt[0] = strikeAt[1] = -1;
            next[0] = beat + random.nextInt(20); next[1] = beat + random.nextInt(20);
        }
    }

    /** How far out the clockwork gathers before it charges in from all sides. */
    private static final double EDGE = 53;

    /** Puts one so far out from a place, on the side away from the middle, where there is room to stand. */
    private void from(Soldier soldier, double x, double z, double far, Random random) {
        double out = Math.atan2(z, x);
        for (int i = 0; i < 90; i++) {
            double way = out + spread(random, 0.12 + i * 0.012), length = Math.max(2, far - random.nextDouble() * (1.5 + i * 0.1));
            double hereX = x + Math.cos(way) * length, hereZ = z + Math.sin(way) * length, room = i < 60 ? 1.7 : 1.1;
            soldier.x = hereX; soldier.z = hereZ;
            if (Citizens.free(hereX, hereZ, 0.9) && gathered.stream().allMatch(g -> Math.hypot(g[0] - hereX, g[1] - hereZ) > room)) break;
        }
        gathered.add(new double[]{soldier.x, soldier.z});
        soldier.floor = Stage.height(soldier.x, soldier.z);
    }
    private final List<double[]> gathered = new ArrayList<>();

    private static double spread(Random random, double most) { return (random.nextDouble() * 2 - 1) * most; }

    /** Different fights the crowd is dealt. */
    private static final int SCRIPTS = 11;

    /**
     * One fight, blow by blow, that many pairs of the crowd perform at once, each in its own place.
     * Models in the same pose at the same moment share one fitted animation curve, so a crowd of
     * hundreds costs the server little more than one of each soldier per script. That is why the
     * blows land on the same beats whoever is fighting. Neighbours get different scripts.
     */
    private static final class Script {
        /** Ticks a replacement takes to run up, how long the fallen lie, and the longest swing before a hit. */
        static final int RUN = 32, LIE = 42, SWING = 27;
        final int number, arriveAt;
        /** The Brassclaws and the Tollkeepers do not fall until the end. */
        final boolean toTheDeath;
        private Random random;
        private int nextShift, returnAt;
        private final int[] next = new int[2], strikeAt = new int[2];
        /** The clockwork is side 0. Each side swings in its own time; the one that kills is the winner. */
        final int[] swing = new int[2], move = new int[2];
        final boolean[] hit = new boolean[2];
        int winner, shifts;
        /** What happens on this beat; {@code swing} counts down to that side's hit, or is -1. */
        boolean arrive, glint, vanish, reappear, taunt, fatal, shift;

        Script(int number, boolean toTheDeath) {
            this.number = number;
            this.toTheDeath = toTheDeath;
            arriveAt = 26 + number * 11;   // the fights begin at the edge of the square, and last of all in the middle
            reset();
        }

        void reset() {
            random = new Random(number * 31L + 5);
            next[0] = arriveAt + random.nextInt(8); next[1] = arriveAt + random.nextInt(12);
            strikeAt[0] = strikeAt[1] = returnAt = -1;
            nextShift = arriveAt + 18 + random.nextInt(30);
            shifts = 0;
        }

        void step(int beat) {
            arrive = beat == arriveAt;
            hit[0] = hit[1] = glint = vanish = reappear = taunt = shift = fatal = false;
            swing[0] = swing[1] = -1;
            if (beat < arriveAt) return;
            if (returnAt >= 0) {   // the fallen one lies, fades, and another runs up in its place
                vanish = beat == returnAt - RUN - 2;
                reappear = beat == returnAt - RUN;
                taunt = beat == returnAt - RUN - LIE + 12;
                if (beat == returnAt) {
                    arrive = true; returnAt = -1;
                    next[0] = beat + random.nextInt(10); next[1] = beat + random.nextInt(10);
                    nextShift = beat + 20 + random.nextInt(30);
                }
                return;
            }
            if (beat == nextShift) {   // they step round each other
                shift = true; shifts++;
                nextShift = beat + 28 + random.nextInt(44);
            }
            for (int side = 0; side < 2; side++) {
                if (strikeAt[side] < 0) {
                    if (beat < next[side]) continue;
                    move[side] = random.nextInt(2);
                    strikeAt[side] = beat + SWING;
                }
                swing[side] = strikeAt[side] - beat;
                if (swing[side] > 0) continue;
                hit[side] = true;
                glint |= random.nextInt(3) == 0;
                strikeAt[side] = -1;
                next[side] = beat + (random.nextDouble() < 0.45 ? random.nextInt(4) : 6 + random.nextInt(26));
                if (random.nextDouble() < 0.11 && toTheDeath) {
                    fatal = true; winner = side;
                    returnAt = beat + LIE + RUN;
                    strikeAt[1 - side] = swing[1 - side] = -1;
                    hit[1 - side] = false;
                    return;
                }
            }
        }
    }

    /** Two of the crowd, performing a script where they stand. */
    private final class Duel {
        final Script script;
        final Soldier machine, foe;
        double machineX, machineZ, foeX, foeZ;
        final int index;
        final Spot spot;

        Duel(Spot spot, Script script, int index) {
            this.script = script;
            this.index = index;
            this.spot = spot;
            stand(Math.sin(index * 2.399) * 0.7, 0, 0, 1);
            machine = new Soldier(spot.machine, true, spawner);
            foe = new Soldier(spot.foe, false, spawner);
        }

        /** Their places: which way round, how far off the middle of their ground, and how close. The clockwork has the outside. */
        private void stand(double turn, double offX, double offZ, double close) {
            turn += Math.atan2(-spot.z, -spot.x);
            double reach = Math.max(spot.machine.reach, spot.foe.reach) * close, x = spot.x + offX, z = spot.z + offZ;
            machineX = x - Math.cos(turn) * reach; machineZ = z - Math.sin(turn) * reach;
            foeX = x + Math.cos(turn) * reach; foeZ = z + Math.sin(turn) * reach;
        }

        /** They circle to new places, every pair its own way. */
        private void shift() {
            var random = new Random(index * 911L + script.shifts * 37L);
            stand(spread(random, 1.2), spread(random, 0.9), spread(random, 0.6), 0.95 + random.nextDouble() * 0.3);
            int ticks = 13;
            for (Soldier soldier : new Soldier[]{machine, foe}) {
                if (soldier.down || soldier.hidden || soldier.running > 0) continue;
                soldier.running = ticks; soldier.returning = false;
                soldier.runX = ((soldier.machine ? machineX : foeX) - soldier.x) / ticks; soldier.runZ = ((soldier.machine ? machineZ : foeZ) - soldier.z) / ticks; soldier.runY = 0;
                soldier.repeat("walk");
            }
        }

        /** Knocked straight back, then in again: two steady moves the client can be told about once. */
        private void knock(Soldier victim, Soldier attacker, double blocks) {
            double dx = victim.x - attacker.x, dz = victim.z - attacker.z, length = Math.max(0.01, Math.hypot(dx, dz));
            victim.running = 4;
            victim.runX = dx / length * blocks * victim.kind.weight / 4; victim.runZ = dz / length * blocks * victim.kind.weight / 4;
            victim.runY = 0;
            victim.returning = true;
            victim.flash();
        }

        private void approach(Soldier soldier, int ticks) {
            double endX = soldier.machine ? machineX : foeX, endZ = soldier.machine ? machineZ : foeZ;
            if (!soldier.machine) {   // the dead do not run up: another climbs out where the last one went down
                soldier.place(endX, endZ, 90);
                soldier.repeat(soldier.kind.idle);
                soldier.sleep(clock);
                return;
            }
            double far = soldier.kind.speed * ticks, way = Math.atan2(endZ, endX);
            soldier.place(endX + Math.cos(way) * far, endZ + Math.sin(way) * far, 0);
            soldier.faceNow(endX, endZ);
            soldier.running = ticks;
            soldier.runX = -Math.cos(way) * far / ticks; soldier.runZ = -Math.sin(way) * far / ticks;
            soldier.runY = (Stage.height(endX, endZ) - soldier.floor) / ticks;
        }

        void reset() {
            var random = new Random(index * 6151L + 11);
            stand(Math.sin(index * 2.399) * 0.7, 0, 0, 1);
            machine.doze(); foe.doze();
            charge(machine, random);
            charge(foe, random);
        }

        /** The clockwork runs in from the edge of the square; the dead brace themselves where they came up, and meet it. */
        private void charge(Soldier soldier, Random random) {
            double endX = soldier.machine ? machineX : foeX, endZ = soldier.machine ? machineZ : foeZ;
            soldier.place(endX, endZ, 0);
            soldier.charge(random);
            soldier.walkAt = soldier.runAt = 0;
            double pace = soldier.kind.speed * soldier.pace;
            int last = script.arriveAt - random.nextInt(7), run;
            if (soldier.machine) {
                run = (int) Math.clamp((EDGE - Math.hypot(endX, endZ)) / pace, 6, last);
                from(soldier, endX, endZ, pace * run, random);
            } else {
                run = 8 + random.nextInt(8);
                double in = Math.clamp(Math.hypot(endX, endZ) - 8.5, 0, pace * run), way = Math.atan2(endZ, endX) + spread(random, 0.5);
                soldier.x = endX - Math.cos(way) * in; soldier.z = endZ - Math.sin(way) * in;
                soldier.floor = Stage.height(soldier.x, soldier.z);
            }
            soldier.faceNow(endX, endZ);
            soldier.legs.clear();
            soldier.charging = true;
            if (soldier.machine) {
                // It never waits its turn standing: it comes on at a walk, and breaks into a run for the last of the way.
                int fast = (int) Math.clamp(Math.round((run - STROLL * last) / (1 - STROLL)), Math.min(run, 8), run);
                int slow = (int) Math.min(last - fast, Math.round((run - fast) / STROLL)), shout = Math.max(0, last - fast - slow);
                double whole = slow * STROLL + fast, dx = (endX - soldier.x) / whole, dz = (endZ - soldier.z) / whole;
                double midX = soldier.x + dx * STROLL * slow, midZ = soldier.z + dz * STROLL * slow, mid = Stage.height(midX, midZ);
                soldier.legs.add(new Leg(CHEER, shout, 0, 0, 0));
                soldier.legs.add(new Leg("walk", slow, dx * STROLL, slow == 0 ? 0 : (mid - soldier.floor) / slow, dz * STROLL));
                soldier.legs.add(new Leg(soldier.kind.run, fast, dx, (Stage.height(endX, endZ) - (slow == 0 ? soldier.floor : mid)) / fast, dz));
            } else {
                soldier.legs.add(new Leg(soldier.kind.idle, last - run, 0, 0, 0));
                soldier.legs.add(new Leg(soldier.kind.run, run, (endX - soldier.x) / run, (Stage.height(endX, endZ) - soldier.floor) / run, (endZ - soldier.z) / run));
            }
            if (!soldier.machine) soldier.sleep(Stage.spawnBeat(soldier.x, soldier.z, index));
            soldier.apply();
        }

        /** The next stretch of the charge; false once it is over. */
        private boolean nextLeg(Soldier soldier) {
            for (Leg leg; (leg = soldier.legs.poll()) != null; ) {
                if (leg.ticks <= 0) continue;
                soldier.repeat(leg.clip);
                soldier.running = leg.ticks; soldier.runX = leg.x; soldier.runY = leg.y; soldier.runZ = leg.z;
                return true;
            }
            return false;
        }

        void step(int beat) {
            if (script.arrive) {
                // From here on the pair keep their script's time, so that its other pairs share their curves.
                for (Soldier soldier : new Soldier[]{machine, foe}) { soldier.legs.clear(); soldier.charging = false; soldier.loop = null; soldier.repeat(soldier.kind.idle); }
            }
            if (script.shift) shift();
            for (int side = 0; side < 2; side++) {
                Soldier attacker = side == 0 ? machine : foe, victim = side == 0 ? foe : machine;
                int move = script.move[side] % attacker.kind.attacks.length;
                if (script.swing[side] == attacker.kind.hits[move]) attacker.act(attacker.kind.attacks[move], BLEND);
                if (!script.hit[side]) continue;
                if (script.glint) {
                    Vec contact = new Vec((attacker.x + victim.x * 2) / 3, 1 + victim.floor + victim.height(), (attacker.z + victim.z * 2) / 3);
                    onScreen.accept(() -> StageEffects.glint(instance, contact, 1.2));
                }
                boolean killed = script.fatal && script.winner == side;
                knock(victim, attacker, killed ? victim.machine ? 2.6 : 0.8 : 1.15 + (index * 7 + beat) % 10 * 0.11);
                int own = script.swing[1 - side];
                if (killed) victim.fall(beat);
                else if (own < 0 || own > 12) victim.flinch();   // otherwise it swings straight through the blow
            }
            Soldier winner = script.winner == 0 ? machine : foe, fallen = script.winner == 0 ? foe : machine;
            if (script.taunt) winner.act(CHEER, BLEND);
            if (script.vanish) {
                Vec place = new Vec(fallen.x, 1.3 + fallen.floor, fallen.z);
                if (fallen.machine) onScreen.accept(() -> StageEffects.at(instance, StageEffects.WISP, place, fallen.kind.scale));
                fallen.hide();
            }
            if (script.reappear) approach(fallen, Script.RUN);
        }

        /** Running up, or drifting back to its place after a blow; then whatever has thrown it. */
        void move() {
            for (Soldier soldier : new Soldier[]{machine, foe}) {
                if (soldier.hidden) continue;
                soldier.wake();
                if (clock < 0) { if (!live(soldier)) soldier.apply(); continue; }
                if (soldier.running == 0 && soldier.charging && !nextLeg(soldier)) { soldier.charging = false; soldier.repeat(soldier.kind.idle); }
                Soldier other = soldier == machine ? foe : machine;
                if (!soldier.charging && !soldier.down && !other.hidden && !soldier.loop.equals(soldier.kind.run)) soldier.face(other.x, other.z);
                if (soldier.running > 0) {
                    soldier.running--;
                    soldier.x += soldier.runX; soldier.z += soldier.runZ; soldier.floor += soldier.runY;
                    if (soldier.running == 0 && !soldier.returning && !soldier.charging && !soldier.down && soldier.loop.equals("walk")) soldier.repeat(soldier.kind.idle);
                    if (soldier.running == 0 && soldier.returning && !soldier.down) {
                        soldier.returning = false;
                        soldier.running = 9;
                        soldier.runX = ((soldier.machine ? machineX : foeX) - soldier.x) / 9; soldier.runZ = ((soldier.machine ? machineZ : foeZ) - soldier.z) / 9;
                    }
                    soldier.apply();
                    continue;
                }
                if (!soldier.down && soldier.standing()) {
                    double dx = (soldier.machine ? machineX : foeX) - soldier.x, dz = (soldier.machine ? machineZ : foeZ) - soldier.z, far = Math.hypot(dx, dz);
                    double step = 0.12;
                    if (far > step) { soldier.x += dx / far * step; soldier.z += dz / far * step; }
                    else { soldier.x += dx; soldier.z += dz; }
                }
                soldier.physics();
                soldier.apply();
            }
        }
    }

    private final Instance instance;
    private final Spawner spawner;
    /** Runs an effect when the client draws the pose the server has now. */
    private final Consumer<Runnable> onScreen;
    private final List<Lane> lanes = new ArrayList<>();
    private final List<Duel> duels = new ArrayList<>();
    private final List<Script> scripts;
    private final List<Soldier> soldiers = new ArrayList<>(), bodies = new ArrayList<>();
    private final java.util.Map<Kind, Deque<Soldier>> pools = new java.util.HashMap<>();
    private Vec shock;
    private int shockAt;
    private int lastBeat;
    /** This beat, for the soldiers. */
    private int clock;

    StageArmy(Instance instance, Spawner spawner, Consumer<Runnable> onScreen) {
        this.instance = instance;
        this.spawner = spawner;
        this.onScreen = onScreen;
        for (Spot spot : CORE) lanes.add(new Lane(spot, lanes.size() + 1));
        for (Lane lane : lanes) { enlist(lane.machineKind, true); enlist(lane.foeKind, false); }
        for (int i = 0; i < 6; i++) { enlist(TICKTICK, true); enlist(HOUND, false); enlist(TINGUARD, true); enlist(BONEGUARD, false); }
        var scripts = new ArrayList<Script>();
        for (int number = 0; number < SCRIPTS * 2; number++) scripts.add(new Script(number % SCRIPTS, number < SCRIPTS));
        // Dealt out script by script: small models share a map between four, and four in step send it once.
        for (Kind[] pair : PAIRS)
            for (int number = 0; number < SCRIPTS; number++)
                for (int i = 0; i < CROWD.size(); i++) {
                    Spot spot = CROWD.get(i);
                    if (spot.machine == pair[0] && spot.foe == pair[1] && part(spot, i) == number)
                        duels.add(new Duel(spot, scripts.get(number + (pair[0] == BRASSCLAW ? SCRIPTS : 0)), i));
                }
        this.scripts = List.copyOf(scripts);
        restart();
    }

    /** Which script a pair performs: one of four for its distance from the middle, so that neighbours differ. */
    private static int part(Spot spot, int index) {
        double in = 1 - Math.clamp((Math.hypot(spot.x, spot.z) - 9) / (REACH - 9), 0, 1);
        return (int) Math.round(in * (SCRIPTS - 4)) + index * 5 % 4;
    }

    private void enlist(Kind kind, boolean machine) {
        Soldier soldier = new Soldier(kind, machine, spawner);
        soldier.near = true;
        soldiers.add(soldier);
        pool(kind).add(soldier);
    }

    private Deque<Soldier> pool(Kind kind) { return pools.computeIfAbsent(kind, _ -> new ArrayDeque<>()); }

    private Soldier take(Kind kind) { return pool(kind).removeFirst(); }

    /** One of the soldiers: the first tick of the film puts every one of them where it begins. */
    boolean casts(GenericModel model) {
        return soldiers.stream().anyMatch(soldier -> soldier.model == model) || duels.stream().anyMatch(duel -> duel.machine.model == model || duel.foe.model == model);
    }
    /** Everybody to where the film begins, before it does. */
    void deal() { lastBeat = clock = -Stage.INTRO; restart(); }

    private void restart() {
        shock = null;
        bodies.clear();
        pools.values().forEach(Deque::clear);
        // Always dealt out in the same order, so every loop casts the same models in the same parts.
        for (Soldier soldier : soldiers) { soldier.hide(); pool(soldier.kind).add(soldier); }
        gathered.clear();
        lanes.forEach(Lane::reset);
        scripts.forEach(Script::reset);
        duels.forEach(Duel::reset);
        settle();
    }

    /** What each of the clockwork does before the attack; the same every time round. */
    private final java.util.Map<Soldier, Citizens.Plan> plans = new java.util.HashMap<>();

    private void settle() {
        var folk = new ArrayList<Soldier>();
        for (Lane lane : lanes) folk.add(lane.machine);
        for (Duel duel : duels) folk.add(duel.machine);
        if (plans.isEmpty()) {
            var citizens = new Citizens(1 - Stage.INTRO);
            var left = new ArrayList<>(folk);
            // First those with a place to be, then the friends who go about in twos, then everybody else.
            for (City.Prop prop : City.props()) {
                boolean bench = prop.model().startsWith("workshop"), cafe = prop.model().startsWith("kiosk");
                if (!bench && !cafe) continue;
                double away = bench ? 2.6 : 5.2, in = Math.toRadians(prop.yaw()), x = prop.x() - Math.sin(in) * away * prop.scale(), z = prop.z() + Math.cos(in) * away * prop.scale();
                Kind kind = bench ? TINGUARD : BRASSCLAW;
                left.stream().filter(s -> s.kind == kind && Math.hypot(s.x - x, s.z - z) < 30).min(java.util.Comparator.comparingDouble(s -> Math.hypot(s.x - x, s.z - z)))
                        .ifPresent(s -> { left.remove(s); plans.put(s, citizens.post(role(s), x, z, prop.yaw() + 180, bench ? "tinker" : "life")); });
            }
            for (int i = 0; i < left.size(); i++) {
                Soldier one = left.get(i), two = null;
                if (one.kind != TINGUARD) continue;
                for (Soldier other : left.subList(i + 1, left.size()))
                    if (other.kind == TINGUARD && Math.hypot(other.x - one.x, other.z - one.z) < 9 && (two == null || Math.hypot(other.x - one.x, other.z - one.z) < Math.hypot(two.x - one.x, two.z - one.z))) two = other;
                if (two == null) continue;
                List<Citizens.Plan> both = citizens.plan(List.of(role(one), role(two)));
                plans.put(one, both.get(0)); plans.put(two, both.get(1));
                left.remove(two); left.remove(i--);
            }
            left.sort(java.util.Comparator.comparingDouble(s -> s.kind.weight));   // the big ones first, while there is room
            for (Soldier one : left) plans.put(one, citizens.plan(List.of(role(one))).getFirst());
        }
        int late = 0;
        for (Soldier soldier : folk) {
            Citizens.Plan plan = plans.get(soldier);
            plan.late = late++ % Stage.LATE;
            plan.next = 0; plan.dx = plan.dz = 0;
            plan.yaw = soldier.yaw = plan.acts.getFirst().yaw();
            soldier.wakes = -100_000;
            soldier.x = plan.x; soldier.z = plan.z; soldier.floor = Stage.height(plan.x, plan.z);
            soldier.model.setGlobalRotation(soldier.yaw + soldier.kind.yawOffset);
            soldier.apply();
        }
    }

    private static Citizens.Role role(Soldier s) {
        double room = s.kind == BRASSCLAW ? 2.1 : s.kind == TINGUARD ? 0.75 : 1;
        return new Citizens.Role(s.kind.model.replace(".bbmodel", ""), room, s.kind.speed * STROLL, s.kind.speed * 1.3, s.x, s.z, s.yaw);
    }

    /** How long the film has waited where it is; set by {@link Stage}. */
    int held;

    /** After a wait: everybody where the film has them on this beat. */
    void resync(int beat) {
        plans.forEach((soldier, plan) -> {
            plan.next = 0; plan.dx = plan.dz = 0;
            soldier.x = plan.x; soldier.z = plan.z;
            for (int at = 1 - Stage.INTRO; at <= beat; at++) {
                while (plan.next < plan.acts.size() && plan.acts.get(plan.next).from() <= at) {
                    Citizens.Act act = plan.acts.get(plan.next++);
                    plan.dx = act.dx(); plan.dz = act.dz(); plan.yaw = act.yaw();
                    soldier.repeat(act.once() ? soldier.kind.idle : act.clip().equals("run") ? soldier.kind.run : act.clip());
                }
                soldier.x += plan.dx; soldier.z += plan.dz;
            }
            soldier.floor = Stage.height(soldier.x, soldier.z);
        });
    }

    /** The next tick of a citizen's day; false for whoever has none. */
    private boolean live(Soldier soldier) {
        Citizens.Plan plan = soldier.machine ? plans.get(soldier) : null;
        if (plan == null) return false;
        int now = clock, begins = 1 - Stage.INTRO + plan.late;
        if (now > begins) { live(soldier, plan); return true; }
        if (now < begins) return true;
        for (clock = 1 - Stage.INTRO; clock < now; clock++) live(soldier, plan);   // what it has missed
        live(soldier, plan);
        Stage.since(soldier.animations, soldier.loop, now);
        return true;
    }
    private void live(Soldier soldier, Citizens.Plan plan) {
        // While the film waits it finishes the way it is on, and stays where that ends.
        while (plan.next < plan.acts.size() && plan.acts.get(plan.next).from() <= clock + (plan.dx != 0 || plan.dz != 0 ? held : 0)) {
            Citizens.Act act = plan.acts.get(plan.next++);
            plan.dx = act.dx(); plan.dz = act.dz(); plan.yaw = act.yaw();
            if (act.once()) { soldier.repeat(soldier.kind.idle); soldier.act(act.clip(), BLEND); }
            else soldier.repeat(act.clip().equals("run") ? soldier.kind.run : act.clip());
        }
        soldier.x += plan.dx; soldier.z += plan.dz;
        soldier.floor += Math.max(-0.2, Math.min(0.2, Stage.height(soldier.x, soldier.z) - soldier.floor));
        double off = ((plan.yaw - soldier.yaw) % 360 + 540) % 360 - 180;
        if (Math.abs(off) > 0.5) {
            soldier.yaw += Math.max(-13, Math.min(13, off * 0.35 + Math.signum(off)));
            soldier.model.setGlobalRotation(soldier.yaw + soldier.kind.yawOffset);
        }
        soldier.apply();
    }

    void step(int beat) {
        if (beat < lastBeat) restart();
        lastBeat = beat;
        clock = beat;
        for (Lane lane : lanes) {
            if (beat < 0) continue;
            if (shock == null) lane.step(beat);
            else aftermath(lane.machine, lane.foe, lane.seed, beat);
        }
        scripts.forEach(script -> script.step(beat));
        for (Duel duel : duels) {
            if (shock == null) duel.step(beat);
            else aftermath(duel.machine, duel.foe, duel.script.number, beat);
            duel.move();
        }
        for (var it = bodies.iterator(); it.hasNext(); ) {
            Soldier body = it.next();
            if (beat - body.fellAt < body.kind.bodyTicks) continue;
            it.remove();
            Vec place = new Vec(body.x, 1.3 + body.floor, body.z);
            if (body.machine) onScreen.accept(() -> StageEffects.at(instance, StageEffects.PUFF, place, body.kind.scale));
            body.hide();
            pool(body.kind).add(body);
        }
        for (Soldier soldier : soldiers) {
            if (soldier.hidden) continue;
            soldier.wake();
            if (clock < 0 && live(soldier)) continue;
            soldier.physics();
            soldier.apply();
        }
    }

    /** The Gravewarden goes under: as the shockwave passes, the ground opens below all its dead, and the clockwork cheers. */
    void win(Point centre, int beat) {
        shock = new Vec(centre.x(), 0, centre.z());
        shockAt = beat;
    }

    /** The beat the ground takes one of the dead back: nearest their master first, the last of them up on the terraces. */
    static int taken(double x, double z, long seed) {
        double far = Math.hypot(x - 4, z);
        return Stage.FALL + 8 + (int) Math.min(152, far * 2.5 + Math.max(0, far - 26) * 1.8 + Math.floorMod(seed * 7, 17));
    }

    private void aftermath(Soldier machine, Soldier foe, long seed, int beat) {
        if (!foe.down && !foe.hidden && beat >= taken(foe.x, foe.z, seed)) {
            if (foe.rising()) { foe.hide(); foe.down = true; foe.fellAt = beat; return; }
            foe.running = 0; foe.returning = false; foe.vx = foe.vz = 0;   // their master is gone: the ground takes them back
            foe.fall(beat);
        }
        if (!machine.standing()) return;
        boolean cheering = CHEER.equals(machine.loop);
        if (!cheering) machine.repeat(machine.kind.idle);
        if (!foe.down) return;
        machine.face(-8, 0);   // towards the Boilermaw
        // Each when its own opponent is gone, but only on some beats: those in step share one animation curve.
        if (!cheering && beat - foe.fellAt >= 8 && Math.floorMod(beat - seed * 5, 7) == 0) machine.repeat(CHEER);
    }

    /** An explosion among the ranks: everyone near is thrown, and most of those hit do not get up. */
    void blast(Point centre, double radius, int beat) {
        scatter(centre, radius);
        for (Lane lane : lanes)
            for (Soldier soldier : new Soldier[]{lane.machine, lane.foe}) {
                if (soldier.down || soldier.hidden) continue;
                double distance = Math.hypot(soldier.x - centre.x(), soldier.z - centre.z());
                if (distance > radius) continue;
                soldier.thrown(centre.x(), centre.z(), 0.8 * (1.2 - distance / radius), 0.75);
                if (soldier.kind.weight > 0.5 && !pool(soldier.kind).isEmpty()) lane.replace(soldier, beat);
            }
    }

    /** The champion running through: the dead are bowled over, its own side is brushed out of its way. */
    void trample(Vec point, Vec way, double radius, int beat) {
        everyone(soldier -> {
            double distance = Math.hypot(soldier.x - point.x(), soldier.z - point.z());
            if (soldier.down || soldier.hidden || distance > radius || soldier.y > 0.05 || soldier.kind.weight < 0.5) return;
            soldier.thrown(point.x() - way.x() * 1.6, point.z() - way.z() * 1.6, soldier.machine ? 0.3 : 0.75, soldier.machine ? 0.1 : 0.6);
            if (soldier.machine) return;
            soldier.flinch();
            Vec contact = new Vec(soldier.x, 1.9 + soldier.floor, soldier.z);
            onScreen.accept(() -> StageEffects.clash(instance, true, contact, 2.2));
        });
        fell(point, radius, beat);
    }

    /** Its claws coming down: every one of the dead near is thrown clear. */
    void bowl(Vec point, double radius) {
        everyone(soldier -> {
            double distance = Math.hypot(soldier.x - point.x(), soldier.z - point.z());
            if (soldier.down || soldier.hidden || soldier.machine || distance > radius) return;
            soldier.thrown(point.x(), point.z(), 0.9 * (1.25 - distance / radius), 0.8);
        });
    }

    /** One of those it hits does not get up, as long as another can take its place. */
    private void fell(Vec point, double radius, int beat) {
        if (shock != null) return;
        for (Lane lane : lanes)
            if (!lane.foe.down && lane.foe.y == 0 && lane.foe.kind.weight > 0.5 && !pool(lane.foe.kind).isEmpty()
                    && Math.hypot(lane.foe.x - point.x(), lane.foe.z - point.z()) < radius + 1 && beat % 3 == 0) { lane.replace(lane.foe, beat); return; }
    }

    private void everyone(Consumer<Soldier> action) {
        for (Lane lane : lanes) { action.accept(lane.machine); action.accept(lane.foe); }
        for (Duel duel : duels) { action.accept(duel.machine); action.accept(duel.foe); }
    }

    /** The crowd's part in an explosion: thrown, and back to the fight. */
    private void scatter(Point centre, double radius) {
        for (Duel duel : duels)
            for (Soldier soldier : new Soldier[]{duel.machine, duel.foe}) {
                double distance = Math.hypot(soldier.x - centre.x(), soldier.z - centre.z());
                if (!soldier.down && distance < radius) soldier.thrown(centre.x(), centre.z(), 0.8 * (1.2 - distance / radius), 0.75);
            }
    }

    /** Someone of either army, for the other's artillery to aim at. */
    Point target(int index, boolean brass) {
        Lane lane = lanes.get(Math.floorMod(index * 11, CORE.size()));
        Soldier foe = brass ? lane.machine : lane.foe;
        return new Vec(foe.x, 1 + foe.floor + foe.height(), foe.z);
    }

}
