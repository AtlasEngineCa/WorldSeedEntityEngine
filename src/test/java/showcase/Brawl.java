package showcase;

import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.instance.Instance;
import showcase.StageEffects.Element;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * The bosses' fight. They never wait for each other: swings overlap, meet, are blocked, dodged or
 * broken off, while both keep moving. Where they stand comes from three slow, uneven curves (how
 * far apart, which way round, and where on the floor), and blows push them off that and let them
 * drift back, so nothing about it repeats on a beat.
 */
final class Brawl {
    private enum Result { HIT, BREAK, CLASH, TRADE, BLOCK, MISS, QUAKE, FINISH }
    /** A clip begun at one beat, whose blow lands some ticks later. */
    private record Move(int at, boolean maw, String clip, Result result, double push) {
        int lands() { return at + contact(clip); }
    }

    /** Ticks from the start of a clip to its blow. */
    private static int contact(String clip) {
        return switch (clip) {
            case "punch_l", "punch_r" -> 18;
            case "stomp" -> 30;
            case "slash" -> 23;
            case "backslash" -> 12;
            case "smash" -> 26;
            default -> 21;   // the two-handed ones, "attack"
        };
    }
    private static int length(String clip) {
        return switch (clip) {
            case "punch_l", "punch_r" -> 32;
            case "backslash" -> 35;
            case "slash" -> 43;
            case "guard" -> 56;
            case "smash" -> 50;
            case "hit" -> 16;
            default -> 45;
        };
    }

    /** The fight runs between these beats; before it they march in, after it the Gravewarden dies. */
    static final int FROM = 104, LAST_BLOW = 700, TO = 711;
    /** For so long he staggers back from the last blow, hangs on his sword and tries to lift it once more: the clip "weak". */
    static final int REEL = 92;
    /** Seconds into that clip and how far back he is by then, in pixels of the model: his feet are put down to match. */
    private static final double[][] BACK = {{0, 0}, {0.35, 5.5}, {0.75, 12}, {1.2, 19}, {1.55, 22}};

    private static final class Fighter {
        final Stage.Actor actor;
        final double scale;
        /** Pushed off its place by blows, lunges and dodges. */
        double offX, offZ, velX, velZ;
        double x, z, yaw, speed;
        /** How far it moved in its last step. */
        double lastX, lastZ;
        String loop = "idle", clip = "";
        int busyUntil, brokenAt = -1, loopSince, frozenUntil, struckAt = -100;
        /** Bent back by a blow, in degrees; springs upright again. */
        double lean, leaning;
        Fighter(Stage.Actor actor, double scale) { this.actor = actor; this.scale = scale; }
        /** Pushed so that it slides about this many blocks before it comes back. */
        void push(double dirX, double dirZ, double blocks) { velX += dirX * blocks / 2.6; velZ += dirZ * blocks / 2.6; }
        void lean(double degrees) { leaning += degrees * 0.55; }
        void settle() {
            velX += -0.02 * offX - 0.27 * velX; velZ += -0.02 * offZ - 0.27 * velZ;
            offX += velX; offZ += velZ;
            leaning += -0.16 * lean - 0.42 * leaning; lean += leaning;
        }
    }

    private final Instance instance;
    private final Stage stage;
    private final Fighter maw, dead;
    private final List<Move> moves = new ArrayList<>();
    /** Beat and distance between the two; eased from one to the next. */
    private final List<double[]> distance = new ArrayList<>();

    Brawl(Stage stage, Instance instance, Stage.Actor maw, Stage.Actor dead) {
        this.stage = stage;
        this.instance = instance;
        this.maw = new Fighter(maw, 2.85);
        this.dead = new Fighter(dead, 2.75);
        script();
    }

    private void maw(int at, String clip, Result result, double push) { moves.add(new Move(at, true, clip, result, push)); }
    private void dead(int at, String clip, Result result, double push) { moves.add(new Move(at, false, clip, result, push)); }
    private void apart(int beat, double blocks) { distance.add(new double[]{beat, blocks}); }

    private void script() {
        // The great smash throws him back (open). He comes straight at it again before the sword is out of the ground.
        apart(FROM, 14); apart(118, 13.4);
        maw(118, "punch_r", Result.HIT, 2.0);
        apart(136, 10.4); apart(147, 11);
        // Its sword goes across him, and he still brings both fists down where it was.
        dead(134, "slash", Result.HIT, 1.6);
        maw(141, "attack", Result.MISS, 3.2);
        apart(157, 10.2); apart(172, 10.4);
        dead(178, "backslash", Result.CLASH, 2.2);
        maw(172, "punch_r", Result.CLASH, 0);
        apart(190, 9.6); apart(204, 13.6); apart(216, 14.2);
        // They circle, for a moment. Then the sword comes down, and the whole field feels it.
        maw(203, "stomp", Result.QUAKE, 1.0);
        apart(233, 12.4); apart(240, 11.4);
        dead(217, "smash", Result.QUAKE, 2.4);
        maw(241, "punch_l", Result.HIT, 1.8);
        apart(259, 10.3); apart(268, 10.6);
        dead(250, "slash", Result.HIT, 1.6);
        maw(262, "punch_r", Result.BREAK, 2.2);
        apart(282, 10.2); apart(296, 13);

        // Under the owl they brawl on without a plan.
        var random = new Random(41);
        String[] fists = {"punch_l", "punch_r", "punch_l", "attack", "punch_r", "stomp"}, sword = {"slash", "backslash", "attack", "backslash", "smash", "slash"};
        int[] free = {292, 288};
        for (int t = 288; t < 454; t += 6 + random.nextInt(13)) {
            int side = random.nextInt(2);
            if (t < free[side]) side = 1 - side;
            if (t < free[side]) continue;
            String clip = (side == 0 ? fists : sword)[random.nextInt(6)];
            double roll = random.nextDouble();
            Result result = clip.equals("stomp") ? Result.QUAKE : roll < 0.5 ? Result.HIT : roll < 0.7 ? Result.BREAK : roll < 0.86 ? Result.MISS : Result.CLASH;
            moves.add(new Move(t, side == 0, clip, result, 1.0 + random.nextDouble() * 1.4));
            free[side] = t + contact(clip) + 3 + random.nextInt(9);
        }
        for (int t = 312; t < 480; t += 13 + random.nextInt(9)) apart(t, 9.8 + random.nextDouble() * 3.4);

        // Over his shoulder: he takes two on his fists, then they hit each other at once.
        apart(488, 12.6); apart(506, 10.4);
        dead(487, "attack", Result.BLOCK, 1.0);
        maw(490, "guard", Result.MISS, 0);
        dead(505, "backslash", Result.BLOCK, 0.7);
        maw(518, "punch_l", Result.HIT, 1.6);
        dead(524, "backslash", Result.HIT, 1.5);
        apart(536, 9.8);
        dead(548, "slash", Result.HIT, 0);         // never gets there
        maw(540, "punch_r", Result.BREAK, 2.4);
        apart(557, 10.2); apart(572, 13.6);
        // Foot and sword come down together.
        maw(562, "stomp", Result.QUAKE, 1.4);
        dead(566, "smash", Result.QUAKE, 1.4);
        apart(592, 12.2);

        // Side on. Nobody steps back any more.
        maw(596, "punch_l", Result.MISS, 2.6);
        dead(600, "slash", Result.HIT, 1.6);
        apart(612, 10.4);
        maw(616, "punch_r", Result.HIT, 1.4);
        dead(626, "backslash", Result.HIT, 1.0);
        apart(634, 9.8);
        maw(640, "attack", Result.TRADE, 0);      // both get through, and both reel from it
        dead(640, "attack", Result.TRADE, 0.9);
        apart(661, 9.4);
        dead(LAST_BLOW - 22, "smash", Result.HIT, 0);   // the sword is up when he gets there first
        maw(LAST_BLOW - 18, "punch_r", Result.FINISH, 3.2);
        apart(684, 10); apart(LAST_BLOW, 10.2); apart(TO, 13);
    }

    /** Which way round they stand, in radians from the line they came in on, and where the middle is. */
    private static double round(int beat) {
        double loose = loose(beat), wide = 1 + 0.5 * Math.max(0, Math.min(1, Math.min((beat - 240) / 40.0, (480 - beat) / 40.0)));
        return loose * wide * (0.30 * Math.sin(beat * 0.031 + 0.6) + 0.22 * Math.sin(beat * 0.0173 + 2.2) + 0.09 * Math.sin(beat * 0.074));
    }
    private static double loose(int beat) { return Math.max(0, Math.min(1, Math.min((beat - FROM) / 45.0, (TO - beat) / 40.0))); }
    Vec middle(int beat) {
        double loose = loose(beat);
        return new Vec(west(beat) + loose * (1.7 * Math.sin(beat * 0.023 + 0.5) + 0.7 * Math.sin(beat * 0.061)), 0, loose * 1.2 * Math.sin(beat * 0.029 + 2));
    }
    /** How far west of the middle it begins: the Gravewarden stands where the monument was, and is driven east from there. */
    static final double WEST = -7;
    private static double west(int beat) { double t = Math.max(0, Math.min(1, (beat - FROM) / 130.0)); return WEST * (1 - t * t * (3 - 2 * t)); }

    private double apartAt(int beat) {
        for (int i = distance.size() - 1; i >= 0; i--) {
            double[] a = distance.get(i);
            if (beat < a[0]) continue;
            if (i == distance.size() - 1) return a[1];
            double[] b = distance.get(i + 1);
            double t = (beat - a[0]) / (b[0] - a[0]);
            return a[1] + (b[1] - a[1]) * t * t * (3 - 2 * t);
        }
        return distance.getFirst()[1];
    }

    void step(int beat) {
        if (beat == 0) for (Fighter fighter : new Fighter[]{maw, dead}) {
            fighter.offX = fighter.offZ = fighter.velX = fighter.velZ = 0; fighter.busyUntil = 0; fighter.brokenAt = -1; fighter.loop = ""; fighter.lean = fighter.leaning = 0; fighter.frozenUntil = 0; fighter.struckAt = -100;
        }
        if (beat < 90 || beat > TO + REEL) return;
        if (beat >= FROM) walk(beat);
        if (beat >= TO) reel(beat - TO);
        for (Move move : moves) {
            Fighter attacker = move.maw ? maw : dead, victim = move.maw ? dead : maw;
            if (beat == move.at) {
                attacker.busyUntil = beat + length(move.clip);
                attacker.clip = move.clip;
                stage.act(attacker.actor, move.clip, 4);
            }
            // Broken off: somebody hit it first.
            if (attacker.brokenAt >= move.at && attacker.brokenAt < move.lands() || move.clip.equals("guard")) continue;
            // Steps into the blow.
            if (beat == move.lands() - 7 && beat >= FROM && move.result != Result.QUAKE) {
                Vec to = towards(attacker, victim);
                attacker.push(to.x(), to.z(), 1.3);
            }
            if (beat == move.lands() - 5 && move.result == Result.MISS) {   // and out of its way
                Vec to = towards(attacker, victim);
                double side = move.at % 2 == 0 ? 1 : -1;
                victim.push(-to.z() * side + to.x() * 0.5, to.x() * side + to.z() * 0.5, move.push);
            }
            if (beat == move.lands()) land(move, attacker, victim, beat);
        }
    }

    private static Vec towards(Fighter from, Fighter to) {
        double dx = to.x - from.x, dz = to.z - from.z, length = Math.max(0.01, Math.hypot(dx, dz));
        return new Vec(dx / length, 0, dz / length);
    }

    private void walk(int beat) {
        if (beat == FROM) { maw.yaw = -90; dead.yaw = 90; maw.x = WEST - 7; dead.x = WEST + 7; maw.z = dead.z = 0; }
        double round = round(beat), half = apartAt(beat) / 2;
        Vec middle = middle(beat);
        for (Fighter fighter : new Fighter[]{maw, dead}) {
            boolean fallen = fighter == dead && beat > TO;
            if (fallen || beat < fighter.frozenUntil) continue;   // held in the blow for a moment
            fighter.settle();
            int side = fighter == maw ? -1 : 1;
            double x = middle.x() + side * Math.cos(round) * half + fighter.offX, z = middle.z() + side * Math.sin(round) * half + fighter.offZ;
            if (fighter == maw && beat > LAST_BLOW) {   // stays where the last blow took him, and then goes after him
                double after = after(beat - TO);
                x = stoodX + (middle.x() - Math.cos(round) * half + 6 - stoodX) * after; z = stoodZ + (middle.z() - Math.sin(round) * half - stoodZ) * after;
            }
            fighter.speed += (Math.hypot(x - fighter.x, z - fighter.z) - fighter.speed) * 0.2;
            fighter.lastX = x - fighter.x; fighter.lastZ = z - fighter.z;
            fighter.x = x; fighter.z = z;
            if (fighter == maw && beat <= LAST_BLOW) { stoodX = x; stoodZ = z; }
        }
        for (Fighter fighter : new Fighter[]{maw, dead}) {
            if (fighter == dead && beat > TO) continue;
            Fighter other = fighter == maw ? dead : maw;
            double want = Math.toDegrees(Math.atan2(-(other.x - fighter.x), other.z - fighter.z)), off = ((want - fighter.yaw) % 360 + 540) % 360 - 180;
            fighter.yaw += Math.max(-7, Math.min(7, off * 0.35));
            // What was struck shivers against the weapon until it lets go.
            double shiver = beat < fighter.frozenUntil && fighter.struckAt > beat - 6 ? ((beat & 1) == 0 ? 0.09 : -0.09) : 0;
            fighter.actor.model().setPosition(new Pos(fighter.x + shiver, 1, fighter.z + shiver * 0.6));
            fighter.actor.model().setGlobalRotation(fighter.yaw, fighter.lean);
            // Feet move while it does; not for less than half a second, so it never dithers.
            String loop = fighter.speed > (fighter.loop.equals("walk") ? 0.035 : 0.06) ? "walk" : "idle";
            if (!loop.equals(fighter.loop) && beat - fighter.loopSince > 10) {
                fighter.loop = loop; fighter.loopSince = beat;
                fighter.actor.animations().playRepeat(loop, 8);
            }
        }
    }

    /** The Boilermaw comes after him, a few slow steps: how much of the way he has gone. */
    private static double after(int t) { double s = Math.max(0, Math.min(1, (t - 28) / 52.0)); return s * s * (3 - 2 * s); }
    private double stoodX, stoodZ;

    private double reelX, reelZ;
    /** The Gravewarden after the last blow, {@code t} ticks on: from here on he goes only backwards, away from where he looks. */
    private void reel(int t) {
        Vec back = new Vec(Math.sin(Math.toRadians(dead.yaw)), 0, -Math.cos(Math.toRadians(dead.yaw)));
        if (t == 0) {
            reelX = dead.x; reelZ = dead.z;
            stage.act(dead.actor, "weak", 4);
            return;
        }
        double way = 0;
        for (int i = 1; i < BACK.length; i++) {
            double s = Math.max(0, Math.min(1, (t / 20.0 - BACK[i - 1][0]) / (BACK[i][0] - BACK[i - 1][0])));
            way += (BACK[i][1] - BACK[i - 1][1]) * s * s * (3 - 2 * s);
        }
        // What is left of the push runs out under his first step.
        double slide = 3 * (1 - Math.pow(0.75, t)), blocks = way / 16 * dead.scale;
        dead.settle();
        dead.x = reelX + back.x() * blocks + dead.lastX * slide; dead.z = reelZ + back.z() * blocks + dead.lastZ * slide;
        dead.actor.model().setPosition(new Pos(dead.x, 1, dead.z));
        dead.actor.model().setGlobalRotation(dead.yaw, dead.lean);
        int lag = dead.actor.model().getVisualLagTicks();
        switch (t) {
            case 6, 13, 23 -> Stage.later(lag, () -> {   // a foot comes down
                Point feet = Stage.ground(dead.actor.model().getPosition()).add(back.x() * 1.6, 0.2, back.z() * 1.6);
                GpuParticles.at(instance, "skid", feet, feet.y(), t == 23 ? 1.3 : 0.9, new Vec(back.x(), 0.25, back.z()));
            });
            case 32, 77 -> stage.onScreen(() -> {   // the point of the sword in the floor
                Point tip = Stage.ground(stage.swordTip());
                StageEffects.at(instance, StageEffects.DUST_RING, tip, t == 32 ? 0.5 : 0.7);
                StageEffects.at(instance, Element.SOUL.bits, tip.add(0, 0.3, 0), 0.6);
                Sounds.at(instance, Sounds.Cue.PROP, tip, t == 32 ? 0.8 : 1);
            });
            case 10, 21, 40, 57, 72, 84 -> stage.onScreen(() -> {   // the fire runs out of him
                StageEffects.at(instance, Element.SOUL.glow, stage.wardenChest(), t == 72 ? 0.8 : 0.5);
                if (t != 40) StageEffects.at(instance, Element.SOUL.bits, stage.wardenChest(), 0.45);
            });
            default -> {}
        }
    }

    private void land(Move move, Fighter attacker, Fighter victim, int beat) {
        Vec to = towards(attacker, victim);
        Element element = move.maw ? Element.FIRE : Element.SOUL;
        Point weapon = weapon(move);
        Point chest = move.maw ? stage.wardenChest() : stage.mawChest();
        Point struck = new Vec(chest.x() - to.x() * 0.8, move.maw ? Math.max(4, Math.min(8, weapon.y())) : chest.y(), chest.z() - to.z() * 0.8);
        double weight = 1 + move.push * 0.18;
        switch (move.result) {
            case HIT, BREAK -> {
                boolean heavy = move.result == Result.BREAK || move.push > 1.4;
                stage.onScreen(() -> {
                    StageEffects.impact(instance, element, struck, weight * 1.15, false);
                    blow(move.maw, struck, to, weight);
                    if (move.maw ? move.result == Result.BREAK : move.push > 1.4) StageEffects.cogs(instance, struck, weight);
                    Sounds.blow(instance, move.maw, struck, heavy);
                    if (move.clip.equals("smash")) Sounds.slam(instance, false, Stage.ground(weapon), 1);
                });
                hold(attacker, victim, beat, heavy ? 4 : 3);
                hurt(victim, to, move.push, beat, move.result == Result.BREAK);
            }
            case CLASH -> {
                if (move.push == 0) return;   // the other half of the same clash
                Point between = new Vec((maw.x * 0.45 + dead.x * 0.55), Math.max(5, weapon.y()), maw.z * 0.45 + dead.z * 0.55);
                stage.onScreen(() -> {
                    StageEffects.meet(instance, between, 1.1);
                });
                hold(attacker, victim, beat, 4);
                victim.lean(-6); attacker.lean(-6);
                victim.push(to.x(), to.z(), move.push);
                attacker.push(-to.x(), -to.z(), move.push);
            }
            case TRADE -> {
                if (move.push == 0) return;   // the other half of it
                Point other = move.maw ? stage.mawChest() : stage.wardenChest();
                Point back = new Vec(other.x() + to.x() * 0.8, other.y(), other.z() + to.z() * 0.8);
                Vec away = to.mul(-1);
                stage.onScreen(() -> {
                    StageEffects.impact(instance, element, struck, 1.4, false);
                    StageEffects.impact(instance, move.maw ? Element.SOUL : Element.FIRE, back, 1.4, false);
                    blow(move.maw, struck, to, 1.3);
                    blow(!move.maw, back, away, 1.3);
                    StageEffects.cogs(instance, move.maw ? back : struck, 1.2);
                    Sounds.blow(instance, true, stage.wardenChest(), true); Sounds.blow(instance, false, stage.mawChest(), true);
                });
                hold(attacker, victim, beat, 5);
                victim.struckAt = attacker.struckAt = beat;
                hurt(victim, to, move.push, beat, true);
                hurt(attacker, away, move.push, beat, true);
            }
            case BLOCK -> {
                Point guard = new Vec(chest.x() - to.x() * 1.6, chest.y() + 0.8, chest.z() - to.z() * 1.6);
                stage.onScreen(() -> { StageEffects.ward(instance, guard, 1.3); blow(move.maw, guard, to.mul(-1), 0.7); });
                hold(attacker, victim, beat, 3);
                victim.lean(-7);
                skid(victim, to, 1);
                victim.push(to.x(), to.z(), move.push);
                attacker.push(-to.x(), -to.z(), 0.6);
            }
            case MISS -> {
                Point ground = Stage.ground(weapon);
                stage.onScreen(() -> {
                    StageEffects.impact(instance, element, ground, 1.0, true);
                    StageEffects.ripple(instance, ground, 6, 1.0, 0.9);
                    StageEffects.debris(instance, ground, 9);
                });
            }
            case QUAKE -> {
                Point ground = Stage.ground(weapon);
                boolean sword = !move.maw;
                stage.onScreen(() -> {
                    StageEffects.impact(instance, element, ground, sword ? 1.8 : 1.4, true);
                    StageEffects.ripple(instance, ground, sword ? 14 : 10, 1.0, sword ? 1.6 : 1.2);
                    StageEffects.debris(instance, ground, sword ? 18 : 10);
                    if (sword) Sounds.sword(instance, ground); else Sounds.at(instance, Sounds.Cue.RUMBLE, ground, 1.5);
                });
                stage.onScreen(() -> { if (sword) StageEffects.runes(instance, ground, 5.5); else StageEffects.vents(instance, ground, 3.2); });
                if (sword) for (int i = 0; i < 9; i++) {   // soul fire where the shockwave passes
                    double angle = i * Math.PI * 2 / 9;
                    Point vent = ground.add(Math.cos(angle) * 6.5, 0, Math.sin(angle) * 6.5);
                    Stage.later(attacker.actor.model().getVisualLagTicks() + 6 + i % 3, () -> StageEffects.at(instance, StageEffects.GEYSER, vent, 1.2));
                }
                Stage.later(6, () -> stage.blast(ground, sword ? 11 : 7));
                hurt(victim, to, move.push, beat, false);
            }
            case FINISH -> {
                Point under = Stage.ground(struck);
                stage.onScreen(() -> {
                    StageEffects.impact(instance, Element.FIRE, struck, 1.7, false);
                    StageEffects.meet(instance, struck, 1.6);
                    StageEffects.cogs(instance, struck, 1.8);
                    StageEffects.at(instance, Element.FIRE.ring, under.add(0, 0.12, 0), 1.6);
                    StageEffects.at(instance, StageEffects.DUST_RING, under, 1.4);
                    StageEffects.fissure(instance, Stage.ground(weapon), under.add(to.mul(7)), 1.8, 1.1, 1.6);
                    StageEffects.ripple(instance, under, 11, 1.1, 1.3);
                    StageEffects.debris(instance, under, 16);
                    blow(true, struck, to, 1.9);
                    Sounds.last(instance, struck);
                });
                hold(attacker, victim, beat, 6);
                hurt(victim, to, move.push, beat, true);
            }
        }
    }

    /** The opening: it comes down on him out of its leap, and he goes back with it. */
    void open(int beat) {
        Vec to = new Vec(-1, 0, 0);
        Point chest = stage.mawChest(), struck = new Vec(chest.x() + 1, chest.y(), chest.z());
        stage.onScreen(() -> {
            blow(false, struck, to, 1.6);
            StageEffects.cogs(instance, struck, 1.7);
            Sounds.blow(instance, false, struck, true);
        });
        hold(dead, maw, beat, 4);
        hurt(maw, to, 4.4, beat, true);
    }

    /** Both stop dead where the blow meets, as if the weight went into it, and only then fly apart. */
    private static void hold(Fighter attacker, Fighter victim, int beat, int ticks) {
        attacker.frozenUntil = beat + ticks - 1; victim.frozenUntil = beat + ticks; victim.struckAt = beat;
    }

    /** Sparks, splinters and dust, thrown the way the blow went. */
    private void blow(boolean fire, Point point, Vec to, double scale) {
        GpuParticles.at(instance, fire ? "blow_fire" : "blow_soul", point, 1, scale, new Vec(to.x(), 0.14, to.z()));
    }

    /** Its feet plough up the floor as it is driven back. */
    private void skid(Fighter victim, Vec to, double weight) {
        for (int i = 0; i < 4; i++) Stage.later(victim.actor.model().getVisualLagTicks() + 4 + i * 3, () -> {
            Point feet = Stage.ground(victim.actor.model().getPosition());
            GpuParticles.at(instance, "skid", feet.add(0, 0.2, 0), feet.y(), 1.1 * weight, new Vec(to.x(), 0.25, to.z()));
        });
    }

    /**
     * Red, bent back and shoved, all on the tick the blow lands. It flinches too, unless its own
     * swing lands in the next moment: then the two trade blows, and only being hit hard stops it.
     */
    private void hurt(Fighter victim, Vec to, double push, int beat, boolean broken) {
        double weight = 1 + push * 0.18;
        victim.push(to.x(), to.z(), push * 1.6 + 0.4);
        victim.lean(-7 - push * 2.4);
        int lag = victim.actor.model().getVisualLagTicks();
        Stage.later(lag, () -> victim.actor.model().setState("hit"));
        Stage.later(lag + 7, () -> victim.actor.model().setState("normal"));
        skid(victim, to, weight);
        if (!broken && swinging(victim, beat)) return;
        victim.brokenAt = beat;
        victim.busyUntil = beat + length("hit");
        stage.act(victim.actor, "hit", 1);
    }

    /** It has begun a swing that has not landed yet. */
    private boolean swinging(Fighter fighter, int beat) {
        for (Move move : moves)
            if ((move.maw ? maw : dead) == fighter && move.at <= beat && move.lands() >= beat && !(fighter.brokenAt >= move.at)) return true;
        return false;
    }

    private Point weapon(Move move) {
        if (!move.maw) return stage.swordTip();
        return switch (move.clip) {
            case "punch_l" -> stage.mawFist("fore_l", 21);
            case "stomp" -> stage.mawFoot();
            default -> stage.mawFist("fore_r", -21);
        };
    }
}
