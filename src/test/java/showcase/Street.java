package showcase;

import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.instance.Instance;
import ca.atlasengine.multipart.animations.AnimationHandler;
import showcase.StageEffects.Element;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

/**
 * What happens in Lantern Street: the morning, the dead breaking out between the shops, and the feast in the evening.
 * Everyone here has a script of their own. The morning and the feast are written ahead; the attack is written when it
 * begins, for wherever the player stands then. While the battle in the middle of the city goes on, they are all under the floor.
 */
final class Street {
    /** When the first of the dead climbs out, alone, and when the rest follow; and when it is over and the camera leaves the square. */
    static final int STRUCK = -880, MORE = STRUCK + 84, SQUARE = 1010 + Brawl.REEL;
    /**
     * The celebration: the camera leaves the square from {@link #SQUARE} on, is over the street, on the quay, out over the
     * lake, and in the evening on the bridge.
     */
    static final int FEAST = SQUARE + 120, QUAY = FEAST + 115, LAKE = QUAY + 95, EVENING = LAKE + 95;
    /** When those in the street go on to the bridge: nobody sees it. */
    private static final int MOVE = QUAY + 12;
    private static final double HIDDEN = -30, WALK = 0.055, RUN = 0.2, CART = 1.8;

    /** The middle of the walk, from the far end of the bridge to the plaza, and how far along each point is. */
    private static final List<double[]> PATH = City.street();
    private static final double[] ALONG = new double[PATH.size()];
    static final double LENGTH;
    static {
        for (int i = 1; i < ALONG.length; i++) ALONG[i] = ALONG[i - 1] + Math.hypot(PATH.get(i)[0] - PATH.get(i - 1)[0], PATH.get(i)[2] - PATH.get(i - 1)[2]);
        LENGTH = ALONG[ALONG.length - 1];
    }

    /** A place on the street: this far along it, and this far to its right. */
    static Vec at(double along, double aside) {
        double[] smooth = middle(along);
        double[] before = middle(along - 2), after = middle(along + 2);
        double dx = after[0] - before[0], dz = after[2] - before[2], far = Math.max(1e-6, Math.hypot(dx, dz));
        return new Vec(smooth[0] - dz / far * aside, smooth[1], smooth[2] + dx / far * aside);
    }

    private static double[] middle(double along) {
        along = Math.max(0, Math.min(LENGTH, along));
        int i = 0;
        while (i < ALONG.length - 2 && ALONG[i + 1] < along) i++;
        double t = (along - ALONG[i]) / Math.max(1e-6, ALONG[i + 1] - ALONG[i]);
        double[] a = PATH.get(i), b = PATH.get(i + 1);
        return new double[]{a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t, a[2] + (b[2] - a[2]) * t};
    }

    /** How far along the street a place is. */
    static double along(double x, double z) {
        int best = 0;
        for (int i = 1; i < PATH.size(); i++)
            if (Math.hypot(PATH.get(i)[0] - x, PATH.get(i)[2] - z) < Math.hypot(PATH.get(best)[0] - x, PATH.get(best)[2] - z)) best = i;
        return ALONG[best];
    }

    /** One line of a script, from a beat on. {@code dx, dz}: the step each tick. */
    private record Cue(int beat, String clip, boolean once, boolean move, double x, double z, double dx, double dz, double yaw, boolean hide) {}

    /** Somebody with a script. It is written in order; every line begins where the last one ended. */
    final class Player {
        final String name;
        final Stage.Actor actor;
        List<Cue> script = new ArrayList<>();
        /** What it does before the attack, and at the feast. What it does in the attack is written when that begins. */
        private List<Cue> morning, evening;
        private int beat = -Stage.INTRO, next;
        private double x, z, yaw;
        private double hereX, hereZ, floor, stepX, stepZ, want, shown;
        private boolean hidden = true;

        Player(String name, float scale) {
            this.name = name;
            actor = spawner.spawn(name + ".bbmodel", "idle", 0, HIDDEN, 0, 0, scale);
            late = players.size() % Stage.LATE;
            players.add(this);
        }

        private Player line(String clip, boolean once, boolean move, double dx, double dz) {
            script.add(new Cue(beat, clip, once, move, x, z, dx, dz, yaw, false));
            return this;
        }
        /** It is here, at once. */
        Player stand(Vec at, double facing) { x = at.x(); z = at.z(); yaw = facing; return line("idle", false, true, 0, 0); }
        Player face(double tx, double tz) { yaw = Citizens.yaw(tx - x, tz - z); return this; }
        /** The first of these clips that this creature has. */
        String can(String... clips) { for (String clip : clips) if (actor.animations().getAnimation(clip) != null) return clip; return "idle"; }
        Player loop(String clip) { return line(clip, false, false, 0, 0); }
        Player once(String clip, int ticks) { line(clip, true, false, 0, 0); beat += ticks; return this; }
        Player until(int when) { beat = Math.max(beat, when); return this; }
        Player rest(int ticks) { beat += ticks; return this; }
        Player go(Vec to, double pace, String clip) {
            double far = Math.hypot(to.x() - x, to.z() - z);
            if (far < 0.2) return this;
            int ticks = Math.max(1, (int) Math.round(far / pace));
            yaw = Citizens.yaw(to.x() - x, to.z() - z);
            line(clip, false, true, (to.x() - x) / ticks, (to.z() - z) / ticks);
            beat += ticks; x = to.x(); z = to.z();
            return this;
        }
        /** Along the street, keeping to one side of it. */
        Player follow(double to, double aside, double pace, String clip) {
            double from = Street.along(x, z), way = Math.signum(to - from);
            for (double s = from + way * 3; way * (to - s) > 0; s += way * 3) go(at(s, aside), pace, clip);
            return go(at(to, aside), pace, clip);
        }
        Player halt() { return line("idle", false, true, 0, 0); }
        Player hide() { script.add(new Cue(beat, "idle", false, true, x, z, 0, 0, yaw, true)); return this; }
        int beat() { return beat; }
        double x() { return x; }
        double z() { return z; }

        /** How many ticks after the film's first it begins: see {@link Stage#LATE}. */
        private final int late;
        void step(int now) {
            int first = 1 - Stage.INTRO;
            if (now < first + late) return;
            if (now > first + late) { go(now); return; }
            for (int missed = first; missed <= now; missed++) go(missed);
            if (!hidden) Stage.since(actor.animations(), loop, now);
        }
        private void go(int now) {
            if (now == 1 - Stage.INTRO) { next = 0; hidden = true; loop = ""; stepX = stepZ = 0; again = null; script = morning; }
            hereX += stepX; hereZ += stepZ;
            if (again != null && next >= script.size() && beat <= now + 1) again.run();
            while (next < script.size() && script.get(next).beat <= now) {
                Cue cue = script.get(next++);
                if (cue.move) { hereX = cue.x; hereZ = cue.z; stepX = cue.dx; stepZ = cue.dz; }
                if (hidden && !cue.hide) { shown = cue.yaw; floor = Stage.height(hereX, hereZ); loop = ""; }
                hidden = cue.hide;
                want = cue.yaw;
                if (cue.hide) {   // nobody sees it: a paused model sends nothing and costs nothing
                    actor.animations().stopOnce(0);
                    actor.animations().playRepeat("idle", 0);
                    actor.animations().playRepeat("idle", AnimationHandler.AnimationDirection.PAUSE);
                    loop = "paused";
                }
                else if (cue.once) actor.animations().playOnce(cue.clip, 3, null);
                else if (!cue.clip.equals(loop)) { loop = cue.clip; actor.animations().playRepeat(cue.clip, 4); }
            }
            double off = ((want - shown) % 360 + 540) % 360 - 180;
            shown += Math.abs(off) < 1 ? off : Math.max(-14, Math.min(14, off * 0.3));
            floor += Math.max(-0.25, Math.min(0.25, Stage.height(hereX, hereZ) - floor));
            Pos at = new Pos(hereX, hidden ? HIDDEN : 1 + floor, hereZ);
            if (!at.samePoint(actor.model().getPosition())) actor.model().setPosition(at);
            if (this == hero) Sounds.knight(instance, hidden ? at : at.add(0, 1, 0));
            if (Math.abs(shown - actor.model().getGlobalRotation()) > 0.2) actor.model().setGlobalRotation(shown);
            if (cart != null) {
                double a = Math.toRadians(shown), px = hereX + Math.sin(a) * CART, pz = hereZ - Math.cos(a) * CART;
                cart.model().setPosition(new Pos(px, hidden ? HIDDEN : 1 + Stage.height(px, pz), pz));
                cart.model().setGlobalRotation(shown);
                boolean rolls = stepX != 0 || stepZ != 0;
                if (rolls != rolling) { rolling = rolls; cart.animations().playRepeat(rolls ? "roll" : "idle", 3); }
            }
        }
        /** Gone until the evening, wherever its script had got to. */
        void vanish() {
            script = evening; next = 0; again = null;
            while (next < script.size() && script.get(next).beat < FEAST - 7) next++;
            hidden = true; stepX = stepZ = 0; loop = "paused";
            actor.animations().stopOnce(0);
            actor.animations().playRepeat("idle", 0);
            actor.animations().playRepeat("idle", AnimationHandler.AnimationDirection.PAUSE);
            actor.model().setPosition(new Pos(hereX, HIDDEN, hereZ));
            if (cart != null) cart.model().setPosition(new Pos(hereX, HIDDEN, hereZ));
        }
        private String loop = "";
        /** What it pulls behind it. */
        private Stage.Actor cart;
        private boolean rolling;
        Vec here() { return new Vec(hereX, 1 + floor, hereZ); }

        /** Its morning and its evening are written: they are kept apart, for what comes between them has no fixed length. */
        private void morningWritten() { morning = script; script = new ArrayList<>(); beat = FEAST - 7; }
        private void eveningWritten() { evening = script; script = morning; }
        /** From here on another script, which begins at this beat where it stands now. */
        private void anew(int from) { script = new ArrayList<>(); next = 0; again = null; beat = from; x = hereX; z = hereZ; yaw = want; }

        /** Nobody's part in the attack has an end: this writes some more of it. */
        private Runnable again;
    }

    private final Instance instance;
    private final StageArmy.Spawner spawner;
    private final Stage stage;
    /** When the attack here begins. */
    private int struck = STRUCK, more = MORE;
    /** Where the first of the dead comes up, as a part of the street. */
    private double stand = STAND;
    private final List<Player> folk = new ArrayList<>(), foes = new ArrayList<>();
    private final List<Player> players = new ArrayList<>();
    private final Random random = new Random(41);
    /** What else happens, on its beat. */
    private final java.util.Map<Integer, List<Runnable>> happenings = new java.util.HashMap<>();
    /** The one the story is about: a small tin knight. */
    final Player hero;

    /** How many of each model the street needs. */
    static int count(String model) {
        return switch (model) {
            case "tinguard.bbmodel" -> 20; case "ticktick.bbmodel" -> 7; case "brassclaw.bbmodel" -> 4; case "boilermaw.bbmodel" -> 1;
            case "boneguard.bbmodel" -> 14; case "marrowhound.bbmodel" -> 10; case "tollkeeper.bbmodel" -> 2;
            case "handcart.bbmodel" -> 1;
            default -> 0;
        };
    }
    /** The knight's pace, and when it has reached the corner. */
    private static final double STEP = 0.066;
    private static final int HELLO = -Stage.INTRO + 170;
    /** Where those who got away take their stand, in front of the monument. */
    private static final double[][] POSTS = {{27, -6}, {30, 1}, {25, 3}, {33, -9}, {29, -12}, {35, 5}, {23, -11}, {37, -3}, {31, 9}};
    private int escaped;
    private int benches;
    private final java.util.Map<String, Integer> cast = new java.util.HashMap<>();
    private Player cast(String name, float scale) {
        if (cast.merge(name, 1, Integer::sum) > count(name + ".bbmodel")) throw new IllegalStateException("Too many in the street: " + name);
        return new Player(name, scale);
    }
    private boolean left(String name) { return cast.getOrDefault(name, 0) < count(name + ".bbmodel"); }
    private static float size(String name) {
        return switch (name) { case "tinguard" -> 0.95f; case "ticktick" -> 1.25f; case "brassclaw", "tollkeeper" -> 1.5f; case "marrowhound" -> 1.25f; case "boneguard" -> 1.15f; case "boilermaw" -> 1.15f; default -> 1; };
    }

    /** Where the hero meets the first of the dead, as a part of the street. */
    static final double STAND = 68;

    Street(Stage stage, Instance instance, StageArmy.Spawner spawner) {
        this.stage = stage; this.instance = instance; this.spawner = spawner;
        hero = cast("tinguard", 1.2f);
        // Those with a place of their own.
        var spots = new ArrayList<>(City.spots());
        spots.sort(Comparator.comparingDouble(s -> along(s.x(), s.z())));
        for (City.Spot spot : spots) {
            Vec here = new Vec(spot.x(), 0, spot.z());
            double cos = Math.cos(Math.toRadians(spot.yaw())), sin = Math.sin(Math.toRadians(spot.yaw()));
            switch (spot.kind()) {
                case "corner" -> {
                    if (cast.getOrDefault("tinguard", 0) > count("tinguard.bbmodel") - 10) continue;
                    for (int i = 0; i < 2; i++) {
                        double side = i == 0 ? -1 : 1;
                        Player one = cast("tinguard", size("tinguard")).stand(here.add(cos * side * 1.05, 0, sin * side * 1.05), spot.yaw() + side * 90);
                        one.rest(i * 35).loop("chat");
                        if (i == 0 && Math.abs(along(spot.x(), spot.z()) - 49.5) < 3) one.until(HELLO + 14).face(at(47, 1).x(), at(47, 1).z()).once(one.can("greet", "chat"), 34).face(here.x(), here.z()).loop("chat");
                        folk.add(one);
                    }
                }
                case "stall" -> {
                    String name = left("brassclaw") ? "brassclaw" : left("ticktick") ? "ticktick" : null;
                    if (name != null) folk.add(cast(name, size(name)).stand(here, spot.yaw()));
                    if (name != null) { Player keeper = folk.getLast(); keeper.loop(name.equals("brassclaw") ? keeper.can("nibble", "life") : keeper.can("beg", "life")); }
                }
                case "bench" -> {
                    if (benches++ % 2 == 0 && left("tinguard")) { Player one = cast("tinguard", size("tinguard")).stand(here.add(sin * 0.64, 0, -cos * 0.64), spot.yaw()); one.loop(one.can("sit", "chat")); folk.add(one); }
                    else if (left("ticktick")) { Player one = cast("ticktick", size("ticktick")).stand(here, spot.yaw()); one.loop(one.can("sleep", "life")); folk.add(one); }
                }
                case "railing" -> {
                    if (left("ticktick")) folk.add(cast("ticktick", size("ticktick")).stand(here.add(sin * 0.95, 0, -cos * 0.95), spot.yaw()).rest(random.nextInt(6) * 7).loop("life"));   // it turns round and round: off the wall
                }
                case "workbench" -> { if (left("tinguard")) folk.add(cast("tinguard", size("tinguard")).stand(here, spot.yaw()).loop("tinker")); }
                case "door" -> {
                    // a block in front of the others' place: his head would be in the awning
                    if (left("boilermaw")) { Player one = cast("boilermaw", size("boilermaw")).stand(here.add(-sin, 0, cos), spot.yaw()); one.loop(one.can("keeper", "life")); folk.add(one); }
                    else if (left("tinguard") && spot.y() > 1) { Player one = cast("tinguard", size("tinguard")).stand(here, spot.yaw()); one.loop(one.can("sweep", "tinker")); folk.add(one); }
                }
                default -> {}
            }
        }
        // Those on their way somewhere, up and down the street.
        if (count("handcart.bbmodel") > 0) {   // a carter comes down the street towards us
            Player one = cast("tinguard", size("tinguard")).stand(at(112, 2.7), 0);
            one.cart = spawner.spawn("handcart.bbmodel", "idle", 0, HIDDEN, 0, 0, 1);
            one.follow(66, 2.7, WALK * 0.95, one.can("carry", "walk")).halt();
            folk.add(one);
        }
        int walkers = 0;
        while (left("tinguard")) {
            boolean up = walkers % 2 == 0;
            double from = up ? 40 + walkers * 9 : 108 - walkers * 8, side = up ? 3.6 : -4.1;
            Player one = cast("tinguard", size("tinguard")).stand(at(from, side), 0);
            one.follow(from + (up ? 1 : -1) * 50, side, WALK, "walk").halt();
            folk.add(one);
            walkers++;
        }
        // The knight: down from the bridge, a hello at the corner, a look at the shops, and on.
        hero.stand(at(36, 1.2), 0).follow(47, 1.2, STEP, "walk").until(HELLO).halt();
        Vec corner = at(49.5, 6);
        hero.face(corner.x(), corner.z()).once(hero.can("greet", "chat"), 36);
        hero.follow(58, 1.2, STEP, "walk").halt();
        Vec shop = at(61.7, 6.5);
        hero.face(shop.x(), shop.z()).once(hero.can("look", "chat"), 52);
        hero.follow(66, 1.0, STEP, "walk").halt();
        String[] kinds = {"boneguard", "marrowhound", "boneguard", "marrowhound", "boneguard", "tollkeeper"};
        for (int i = 0; left("boneguard") || left("marrowhound"); i++) {
            String name = kinds[i % kinds.length];
            foes.add(cast(left(name) ? name : left("boneguard") ? "boneguard" : "marrowhound", size(left(name) ? name : left("boneguard") ? "boneguard" : "marrowhound")));
        }
        hero.follow(84, 1.0, STEP, "walk").halt();
        folk.addFirst(hero);
        for (var some : List.of(folk, foes)) some.forEach(Player::morningWritten);
        evening(folk);
        for (var some : List.of(folk, foes)) some.forEach(Player::eveningWritten);
    }

    /** The attack, from this beat of the street on, in front of somebody who stands there. */
    void strike(int beat, Pos player) {
        struck = beat; more = beat + MORE - STRUCK; escaped = 0; cry = more + 110;
        stand = Math.max(48, Math.min(LENGTH - 30, progress(player) + 9.4));   // it comes up 13 blocks ahead
        folk.forEach(one -> one.anew(beat));
        foes.forEach(foe -> foe.anew(beat));
        striking = true;
        attack();
        Vec pit = at(stand + 3.6, -0.6).add(0, 1, 0);
        stage.onScreen(() -> { Sounds.at(instance, Sounds.Cue.PIT_OPEN, pit, 1.2); Sounds.at(instance, Sounds.Cue.SLAM_SOUL, pit, 1); Sounds.at(instance, Sounds.Cue.COLLAPSE, pit, 0.6); });
    }
    /** One of the dead screams. {@code first}: the one that comes up before the player. */
    private void scream(Player foe, boolean first) {
        stage.onScreen(() -> {
            Vec mouth = foe.here().add(0, 1.6, 0);
            Sounds.at(instance, first ? Sounds.Cue.SCREAM : Sounds.Cue.CRY, mouth, 1);
            if (first) Sounds.at(instance, Sounds.Cue.ROAR, mouth, 1);
        });
    }
    /** The next beat that one of them screams at, on the player's way to the square. */
    private int cry = Integer.MAX_VALUE;
    private void cry(int beat) {
        cry = beat + 90 + random.nextInt(110);
        var players = instance.getPlayers().iterator();
        if (!players.hasNext()) return;
        Pos ears = players.next().getPosition();
        var near = foes.stream().filter(foe -> !foe.hidden && foe.here().distance(ears) > 5 && foe.here().distance(ears) < 30).toList();
        if (near.isEmpty()) return;
        Player foe = near.get(random.nextInt(near.size()));
        if (foe.stepX == 0 && foe.stepZ == 0) foe.actor.animations().playOnce(StageArmy.CHEER, 3, null);
        scream(foe, false);
    }
    /** What else happens in it; and whether that is being written. */
    private final java.util.Map<Integer, List<Runnable>> drama = new java.util.HashMap<>();
    private boolean striking;

    /** How far along the street a place is, between the points of its path too, so that it never jumps. */
    static double progress(Pos at) {
        double best = 0, nearest = Double.MAX_VALUE;
        for (int i = 0; i < PATH.size() - 1; i++) {
            double ax = PATH.get(i)[0], az = PATH.get(i)[2], dx = PATH.get(i + 1)[0] - ax, dz = PATH.get(i + 1)[2] - az;
            double t = Math.max(0, Math.min(1, ((at.x() - ax) * dx + (at.z() - az) * dz) / Math.max(1e-6, dx * dx + dz * dz))), far = Math.hypot(ax + dx * t - at.x(), az + dz * t - at.z());
            if (far < nearest) { nearest = far; best = ALONG[i] + (ALONG[i + 1] - ALONG[i]) * t; }
        }
        return best;
    }

    /**
     * One of the dead climbs out in the middle of the street, and everybody stops and stares at it. Then the ground
     * opens all along the street, and they run to the square. The knight and a few big ones stay and fight.
     */
    private void attack() {
        for (int i = 0; i < foes.size(); i++) {
            Player foe = foes.get(i);
            String name = foe.name;
            // The first one right in front of the player; the rest all along the street, but not under them.
            double out = (i + 1) / 2 * 2.6 * (i % 2 == 0 ? 1 : -1), aside = i == 0 ? 0.3 : (i * 37 % 11 - 5) * 0.95;
            double where = Math.max(62, Math.min(LENGTH * 0.97, stand + 5 + Math.abs(out) * (i % 4 == 3 ? -0.4 : 1.1)));
            if (i > 0) {
                where = 40 + (LENGTH - 46) * (i * 11 % foes.size()) / foes.size();
                if (Math.abs(where - stand + 11) < 6) where += where < stand - 11 ? -6 : 6;
            }
            Vec pit = i == 0 ? at(stand + 3.6, -0.6) : at(where, aside);
            int wake = i == 0 ? struck : more + i * 5 % 47;
            foe.until(wake).stand(pit, i == 0 ? Citizens.yaw(at(stand, 0).x() - pit.x(), at(stand, 0).z() - pit.z()) : random.nextDouble() * 360);
            boolean bursts = i > 0 && i % 3 != 2 && foe.can("burst").equals("burst");
            foe.once(bursts ? "burst" : "rise", bursts ? 22 : name.equals("tollkeeper") ? 41 : 31);
            // It looks round at them all, and calls the others.
            if (i == 0) {
                foe.halt().rest(more - struck - 31 - 22).once(StageArmy.CHEER, 38).halt();
                for (int when : new int[]{struck + 11, more - 22}) happen(when, () -> scream(foe, true));
            } else happen(wake + 12, () -> scream(foe, false));
            happen(wake, () -> stage.onScreen(() -> {
                Vec floor = foe.here();
                StageEffects.at(instance, "pit", floor, 1.2);
                StageEffects.ripple(instance, floor, 4, 1.0, 0.7);
                if (bursts) StageEffects.debris(instance, floor, 4);
            }));
        }
        Player first = foes.getFirst();
        var free = new ArrayList<>(foes);
        int brave = 0;
        for (Player one : folk) {
            double x = one.x(), z = one.z(), here = along(x, z), far = Math.abs(here - stand - 5);
            one.script.removeIf(cue -> cue.beat > struck + 10);
            // Heads turn, the nearest first; some take a closer look.
            one.beat = struck + 10 + (int) (far * 0.7) + random.nextInt(8);
            one.x += one.stepX * (one.beat - struck); one.z += one.stepZ * (one.beat - struck);   // until then it goes on as before
            one.face(first.x(), first.z()).halt();
            if (one.cart == null && far < 34) one.rest(4 + random.nextInt(12)).once(one.can("look", "idle"), 0);
            // And then they understand.
            one.until(more + 5 + (int) (far * 0.35) + random.nextInt(10));
            boolean fights = one == hero || one.cart == null && !one.name.equals("ticktick") && far < 30 && brave < 5 && (!one.name.equals("tinguard") || random.nextInt(3) == 0);
            if (fights && !free.isEmpty()) {
                if (one != hero) brave++;
                one.once("alarm", 26);
                if (one == hero && one.can("ready").equals("ready")) one.once("ready", 26).loop("stance");
                Player foe = one == hero ? first : free.stream().min(Comparator.comparingDouble(f -> Math.hypot(f.x() - x, f.z() - z))).orElseThrow();
                free.remove(foe);
                fight(one, foe);
                continue;
            }
            one.once("alarm", 14 + random.nextInt(14));
            double pace = RUN * (1.05 + random.nextDouble() * 0.35), side = Math.max(1.9, 1.9 + random.nextDouble() * 2) * (random.nextBoolean() ? 1 : -1);
            flee(one, side, pace);
        }
        for (Player foe : free) {   // nobody stood up to these: they are after the ones who run
            double here = along(foe.x(), foe.z());
            foe.rest(random.nextInt(8)).follow(Math.min(LENGTH, here + 30), (random.nextInt(9) - 4) * 0.8, RUN * 0.95, run(foe.name)).halt();
            // Up and down the street after that, with a swing at whatever is near.
            foe.again = () -> {
                double now = along(foe.x(), foe.z()), to = Math.max(40, Math.min(LENGTH * 0.95, now + (random.nextBoolean() ? 1 : -1) * (8 + random.nextInt(12))));
                boolean runs = random.nextInt(3) == 0;
                foe.rest(5 + random.nextInt(25)).once(random.nextInt(4) == 0 ? StageArmy.CHEER : "attack", 34).follow(to, (random.nextInt(9) - 4) * 0.8, runs ? RUN * 0.95 : WALK * 1.3, runs ? run(foe.name) : "walk").halt();
            };
        }
    }

    /**
     * Everybody runs to the square, for as long as the player is on the way there. The first few take their
     * stand in front of the monument. The others go round the corner of the square, where nobody in the street sees them,
     * and some time later somebody comes running over the bridge.
     */
    private void flee(Player one, double side, double pace) {
        String run = one.cart != null ? one.can("carry", "walk") : run(one.name);
        if (one.cart != null) pace = WALK * 2.2;
        one.follow(LENGTH * 0.99, side, pace, run);
        if (one.cart == null && escaped < POSTS.length) {
            double[] post = POSTS[escaped++];
            one.go(new Vec(post[0], 0, post[1]), pace, run).face(0, 0).halt();
            if (one.can("ready").equals("ready")) one.once("ready", 30).loop("stance");
            return;
        }
        double round = side > 0 ? -18 : 18, fast = pace;   // its right is north on the way to the square
        one.again = () -> one.go(new Vec(43, 0, round), fast, run).hide().rest(20 + random.nextInt(200))
                .stand(new Vec(175.3, 0, round < 0 ? 5 : 20), 90).follow(LENGTH * 0.99, side, fast, run);
    }

    private static String run(String name) { return name.equals("ticktick") || name.equals("boilermaw") ? "walk" : "run"; }
    private static double reach(String name) { return switch (name) { case "brassclaw", "tollkeeper" -> 2.2; case "boilermaw" -> 2.4; default -> 1.2; }; }
    private static int hits(String name) { return switch (name) { case "tinguard" -> 15; case "marrowhound" -> 13; case "boneguard" -> 12; case "tollkeeper" -> 19; case "boilermaw" -> 20; default -> 17; }; }

    /** Two run at each other and trade blows for as long as the player is in the street. */
    private void fight(Player one, Player foe) {
        double dx = foe.x() - one.x(), dz = foe.z() - one.z(), far = Math.max(0.1, Math.hypot(dx, dz)), gap = reach(one.name) + reach(foe.name);
        Vec there = new Vec(foe.x() - dx / far * gap, 0, foe.z() - dz / far * gap);
        one.go(there, RUN, run(one.name)).halt();
        foe.face(there.x(), there.z()).loop("idle");
        int beat = Math.max(one.beat(), foe.beat()) + 4;
        Vec middle = new Vec((there.x() + foe.x()) / 2, 0, (there.z() + foe.z()) / 2);
        blows(one, foe, middle, beat, beat + 200);
        one.again = () -> blows(one, foe, middle, one.beat() + 10, one.beat() + 200);
    }

    private void blows(Player one, Player foe, Vec middle, int beat, int until) {
        boolean mine = random.nextBoolean();
        while (beat < until) {
            Player attacker = mine ? one : foe, victim = mine ? foe : one;
            int land = hits(attacker.name);
            attacker.until(beat).once("attack", 0);
            victim.until(beat + land).once("hit", 0);
            boolean brass = mine;
            happen(beat + land, () -> stage.onScreen(() -> {
                StageEffects.clash(instance, brass, middle.withY(1 + Stage.height(middle.x(), middle.z()) + 1.4), 1.3);
                victim.actor.model().setState("hit");
                Stage.later(5, () -> victim.actor.model().setState("normal"));
            }));
            beat += land + 10 + random.nextInt(26);
            if (random.nextDouble() < 0.72) mine = !mine;
        }
    }

    /**
     * It is over, and the whole city is out: all along the street and down on the quay. While the camera is on the quay,
     * most of those in the street go on to the bridge, where the knight is.
     */
    private void evening(List<Player> folk) {
        var chance = new Random(43);
        // Where everybody is, on the quay and in the street, and how much room each takes.
        var quay = new ArrayList<double[]>();
        var street = new ArrayList<double[]>();
        // The big ones first, while there is room.
        var guests = new ArrayList<>(folk);
        guests.remove(hero);
        guests.sort(Comparator.comparingDouble((Player one) -> one.cart != null ? -9 : -room(one.name)));
        var many = new java.util.HashMap<String, Integer>();
        var above = new ArrayList<Player>();
        int runs = 0;
        for (Player one : guests) {
            int number = many.merge(one.name, 1, Integer::sum);
            if (one.cart != null) one.stand(at(84, LANE), 0).until(FEAST - 5).follow(76, LANE, WALK * 0.95, one.can("carry", "walk")).halt();
            else if (one.name.equals("tinguard") && number == 2) {   // strolls along the quay
                one.stand(at(73, -14), 0).until(QUAY - 10).follow(80, -14, WALK, "walk");
                cheer(one, QUAYS, chance, number);
                continue;
            }
            else if (number % 3 == 0 && one.name.equals("tinguard") || number % 2 == 0 && one.name.equals("ticktick") || number == 2 && one.name.equals("brassclaw")) {
                cheer(one.stand(place(one, chance, 64, 89, -17.6, -11.3, quay), 0), QUAYS, chance, quay.size());
                continue;
            }
            else if (one.name.equals("tinguard") && runs < 2) {
                one.stand(at(102 + runs * 5, LANE), 0).until(FEAST - 5).follow(86 + runs * 4, LANE, RUN * 0.8, "run");
                cheer(one, at(110, 0), chance, runs++);
            }
            else cheer(one.stand(place(one, chance, 62, room(one.name) > 1.5 ? 86 : 99, -4.3, 4.3, street), 0), at(116, 0), chance, street.size());
            above.add(one);
        }
        // The knight in the middle, one in six stays where they are, and three come running over from the street.
        Vec centre = at(PARTY, 0);
        hero.until(MOVE).stand(centre, 0).face(at(PARTY - 10, 0).x(), at(PARTY - 10, 0).z()).halt().loop(StageArmy.CHEER);
        street.add(new double[]{centre.x(), centre.z(), 1.6});
        for (int i = 0; i < above.size(); i++) {
            Player one = above.get(i);
            if (i % 6 == 5) continue;
            one.until(MOVE + i).hide().rest(4);
            if (one.name.equals("tinguard") && one.cart == null && runs < 5) {
                one.stand(at(58 + runs * 4, LANE), 0).until(EVENING + 10).follow(52, LANE, RUN * 0.75, "run").follow(19 + runs * 7, runs % 2 == 0 ? 0.9 : -0.9, RUN * 0.75, "run");
                cheer(one, at(5, 0), chance, runs++);
                continue;
            }
            boolean over = one.name.equals("boilermaw") || one.name.equals("brassclaw") || one.cart != null;   // the camera passes close by those on the bridge
            Vec here = over ? place(one, chance, 55, 94, -4.4, 4.4, street) : place(one, chance, 26, 42, -5, 5, street);
            cheer(one.stand(here, 0), over ? at(24, 0) : at(along(here.x(), here.z()) - 3, 0), chance, i);
        }
        // Sparks and cogs go up over the street, over the roofs across the water, and over the bridge until the camera leaves.
        for (int i = 0; i < 5; i++) burst(FEAST + 6 + i * 23, at(66 + i * 17 % 31, i % 2 == 0 ? 3 : -3.5), i == 2 ? 3.5 : 0, i == 2, 0.6);
        for (int i = 0; i < 3; i++) burst(QUAY + 14 + i * 30, at(74 + i * 13 % 17, -14.5), i == 1 ? 3.5 : 0, i == 1, 0.55);
        for (int i = 0; i < 6; i++) burst(LAKE + 4 + i * 15, at(60 + i * 19 % 41, (i * 7 % 5 - 2) * 6), 20, false, 1.5);
        for (int i = 0; i < 12; i++) burst(EVENING + 6 + i * 21, at(PARTY + (i * 5 % 9 - 4) * 3.2, (i % 2 == 0 ? 1 : -1) * (2.6 + i % 3)), i % 3 == 1 ? 3.5 : 0, i % 3 == 1, i % 3 == 1 ? 1 : 0.55);
    }
    /** Turned towards a place, though nobody looks quite the same way, and cheering from another moment on than the next one. */
    private static void cheer(Player one, Vec to, Random chance, int number) {
        double off = (chance.nextDouble() - 0.5) * 70;
        one.face(to.x(), to.z());
        one.yaw += off;
        one.halt().rest(number * 5 % 17).loop(StageArmy.CHEER);
    }
    private void burst(int beat, Vec spot, double up, boolean cogs, double scale) {
        happen(beat, () -> stage.onScreen(() -> {
            Vec from = new Vec(spot.x(), 1 + Stage.height(spot.x(), spot.z()) + up, spot.z());
            if (cogs) StageEffects.cogs(instance, from, scale); else StageEffects.at(instance, StageEffects.VICTORY, from, scale);
        }));
    }
    /** Somewhere between these parts of the street with room for this one: away from the others, from the way along it, and from the camera's. */
    private static Vec place(Player one, Random chance, double from, double to, double left, double right, List<double[]> taken) {
        double room = one.cart != null ? 2.2 : room(one.name), most = -1;
        Vec best = null;
        for (int tries = 0, found = 0; tries < 4000 && found < 14; tries++) {
            double along = from + chance.nextDouble() * (to - from), aside = left + chance.nextDouble() * (right - left);
            Vec spot = at(along, aside);
            boolean free = left < -10 ? !(along > 71 && Math.abs(aside + 14) < 0.7 + room * 0.7)
                    : along < 49 ? Math.abs(aside) > 2 + room : Math.abs(aside - LANE) > 1 + room * 0.7 && (!one.name.equals("boilermaw") || Math.abs(aside) > 1.5);
            if (!free || City.blocked(spot.x(), spot.z(), room * 0.9)) continue;
            double near = taken.stream().mapToDouble(t -> Math.hypot(t[0] - spot.x(), t[1] - spot.z()) - t[2] - room).min().orElse(99);
            if (near < 0.1) continue;
            found++;
            if (near > most) { most = near; best = spot; }
        }
        if (best == null) throw new IllegalStateException("No room at the feast for " + one.name);
        taken.add(new double[]{best.x(), best.z(), room});
        return best;
    }
    /** Where those on the quay look: the camera comes from there. */
    private static final Vec QUAYS = at(98, -16);
    /** The side of the street that is kept free for those who walk. */
    private static final double LANE = 2.7;
    /** Where the party is, along the street. */
    private static final double PARTY = 53;
    private static double room(String name) { return switch (name) { case "brassclaw" -> 1.6; case "boilermaw" -> 1.7; case "ticktick" -> 1.15; default -> 0.8; }; }

    private void happen(int beat, Runnable what) { (striking ? drama : happenings).computeIfAbsent(beat, b -> new ArrayList<>()).add(what); }

    /** Somebody of the street: the first tick of the film puts them where they begin. */
    boolean casts(Stage.Actor actor) { return players.stream().anyMatch(player -> player.actor == actor); }
    private boolean left;
    /** Everybody away until the evening: the film has gone on to the square. */
    void leave() { left = true; players.forEach(Player::vanish); }

    void step(int beat) {
        // While the camera is in the middle of the city there is nobody here.
        if (beat == 1 - Stage.INTRO) { left = striking = false; drama.clear(); more = Integer.MAX_VALUE; }
        if (left && beat < FEAST - 7) return;
        for (Player player : players) player.step(beat);
        if (striking && !left && beat >= cry) cry(beat);
        (left ? happenings : drama).getOrDefault(beat, List.of()).forEach(Runnable::run);
        if (beat == more) stage.onScreen(() -> {
            Vec floor = at(stand + 9, 0).add(0, 1, 0);
            StageEffects.impact(instance, Element.SOUL, floor.add(0, 1, 0), 1.4, true);
            StageEffects.debris(instance, floor, 10);
        });
    }

    // ---- the camera's way through it

    /** Over the bridge with the knight and on past the shops, up to where the player takes over: see {@link Stage#STREET}. */
    static void morning(Takes take) {
        int start = -Stage.INTRO;
        key(take, start, 22, -3.6, 5.2, 40, 1.0, 1.6);
        key(take, start + 90, 31, -2.8, 3.2, 46, 1.6, 1.7);
        key(take, start + 170, 39.5, -1.6, 2.7, 50, 2.6, 1.7);
        key(take, start + 240, 42.5, -1.5, 2.7, 53, 2.2, 1.7);
        key(take, start + 375, 50, -1.4, 2.8, 62, 2.6, 1.7);
        key(take, start + 440, 52.5, -1.4, 2.8, 65, 1.6, 1.7);
        key(take, STRUCK, 57, -1.4, 2.8, 72, 0, 1.6);
    }

    /** Low over the street from the plaza's arches, and slowly down to them. */
    static void feast(Takes take) {
        take.at(FEAST, 72, 13.5, -1, 100, 4, 1).at(QUAY, 86, 10.5, -0.5, 112, 3.5, 5);
    }
    /** Down along the quay, from the foot of the stairs. */
    static void quay(Takes take) {
        take.at(QUAY, 83.5, 3.4, 14.5, 108, -2, 22).at(LAKE, 87, 2.6, 15.8, 109, -2, 22.4);
    }
    /** The street, the bridge and the roofs behind them from out over the lake. */
    static void lake(Takes take) {
        take.at(LAKE, 158, 18, 36, 124, 6, 10).at(EVENING, 150, 17, 40, 126, 6, 8);
    }

    /** Close in on the knight, then slowly back and up over the bridge, between all the others. */
    static void home(Takes take) {
        key(take, EVENING, 45, -0.8, 2.6, 55, 0.1, 1.7);
        key(take, EVENING + 95, 42, -0.7, 3.2, 54, 0.1, 1.6);
        key(take, EVENING + 185, 30, -0.4, 4.4, 47, 0.1, 1.7);
        key(take, EVENING + 285, 18, -0.2, 6.0, 40, 0.1, 1.6);
    }

    private static void key(Takes take, int beat, double along, double aside, double up, double toAlong, double toAside, double toUp) {
        Vec eye = at(along, aside), look = at(toAlong, toAside);
        take.at(beat, eye.x(), eye.y() + up, eye.z(), look.x(), look.y() + toUp, look.z());
    }
}
