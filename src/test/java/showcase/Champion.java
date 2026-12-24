package showcase;

import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.instance.Instance;
import showcase.StageEffects.Element;

import java.util.List;

/**
 * The great Brassclaw the camera follows: it holds the southern wing, then sets off round the duel below the owl,
 * bowling over the dead, leaping and coming down claws first, and ends on the Tollkeeper that waits for it.
 */
final class Champion {
    static final float SCALE = 2.3f, RIVAL_SCALE = 2.1f;
    private static final double RADIUS = 17.5;
    /** When it sets off, when it is at full pace, and when it draws up. */
    private static final int GO = 290, PACE = 320, STOP = 462;
    private static final int LEAP = 17;
    /** The beats its claws come down on; the last one is the Tollkeeper's end. */
    private static final List<Integer> SLAMS = List.of(405, 436, 468);
    private static final int KILL = SLAMS.getLast();

    private final Stage stage;
    private final StageArmy army;
    private final Instance instance;
    private final Stage.Actor crab, toll;
    private final double phase, speed;
    private String clip = "", tollClip = "";

    Champion(Stage stage, StageArmy army, Instance instance, Stage.Actor crab, Stage.Actor toll, double phase, double speed) {
        this.stage = stage; this.army = army; this.instance = instance; this.crab = crab; this.toll = toll;
        this.phase = phase + 0.5; this.speed = speed;
    }

    /** How far round it is, in ticks at full pace: standing, then running, then slowing over {@code settle} ticks. */
    private static double along(double beat, double settle) {
        double t = Math.max(0, beat - GO), up = PACE - GO, s = t < up ? t * t / (2 * up) : t - up / 2;
        double over = GO + s - (STOP - up / 2);
        return over <= 0 ? GO + s : STOP - up / 2 + settle * (1 - Math.exp(-over / settle));
    }

    private Vec round(double along) {
        double angle = phase + along * speed;
        return new Vec(Math.cos(angle) * RADIUS, 0, Math.sin(angle) * RADIUS);
    }

    private Vec at(double beat) { return round(along(beat, 9)); }

    private Vec heading(double along) {
        double angle = phase + along * speed;
        return new Vec(-Math.sin(angle), 0, Math.cos(angle));
    }

    private Vec tollPlace() { return at(KILL).add(heading(along(KILL, 9)).mul(4.6)); }

    private void crabClip(String name) {
        if (!clip.equals(name)) { clip = name; crab.animations().playRepeat(name, 6); }
    }

    private void tollClip(String name) {
        if (!tollClip.equals(name)) { tollClip = name; toll.animations().playRepeat(name, 6); }
    }

    private static double yaw(Vec way) { return Math.toDegrees(Math.atan2(-way.x(), way.z())); }

    void step(int beat) {
        // Before it all starts the crab waits where its charge begins, and the Tollkeeper climbs out where its own does.
        boolean waiting = beat < 0;
        if (beat == -44) toll.animations().playOnce("rise", 0, null);
        boolean under = beat < -44;
        beat = Math.max(0, beat);
        Vec here = at(beat), way = heading(along(beat, 9));
        int arrive = 96;
        double lift = 0;
        if (beat < arrive) {   // in with the charge, out of the west
            here = here.add(-0.29 * (arrive - beat), 0, -0.03 * (arrive - beat));
            way = new Vec(1, 0, 0.1);
            crabClip(waiting ? "idle" : "run");
        } else if (beat < GO) {
            // Holding its ground: it turns this way and that, and strikes in its own time.
            way = new Vec(1, 0, 0.35 * Math.sin(beat * 0.045)).lerp(way, Math.clamp((beat - GO + 24) / 24.0, 0, 1));
            crabClip("idle");
            for (int hit : new int[]{128, 171, 203, 252}) {
                if (beat == hit - LEAP) crab.animations().playOnce("attack", 4, null);
                if (beat == hit) slam(here.add(way.normalize().mul(3.4)), 3.6, 0.7);
            }
        } else if (beat < KILL + 6) {
            crabClip("run");
            for (int hit : SLAMS) {
                if (beat == hit - LEAP) crab.animations().playOnce("attack", 4, null);
                double t = (beat - hit + 12) / 12.0;
                if (t > 0 && t < 1) lift = 4 * (hit == KILL ? 2.8 : 2) * t * (1 - t);
                if (beat == hit) slam(here.add(way.mul(3.6)), hit == KILL ? 5 : 4, hit == KILL ? 1.5 : 1.1);
            }
            army.trample(here.add(way), way, 2.9, beat);
            if (lift == 0 && beat % 3 == 0) {
                Vec feet = here.sub(way.mul(1.4)).withY(1);
                stage.onScreen(() -> StageEffects.at(instance, "charge", feet, SCALE));
            }
        } else {
            crabClip(StageArmy.CHEER);   // the Tollkeeper was the last that dared
        }
        crab.model().setPosition(new Pos(here.x(), 1 + lift, here.z()));
        crab.model().setGlobalRotation(yaw(way));

        Vec place = tollPlace(), towards = beat < GO ? new Vec(1, 0, -0.2) : here.sub(place);
        if (beat == KILL + 84) toll.model().setPosition(new Pos(0, -30, 0));
        if (beat > KILL + 84) return;
        if (beat < arrive) { place = place.add(0.3 * (arrive - beat), 0, 0); towards = new Vec(-1, 0, 0); tollClip(waiting ? "idle" : "run"); }
        else if (beat < KILL) tollClip("idle");
        for (int swing : new int[]{140, 212, 281, 344, 396}) if (beat == swing) toll.animations().playOnce("attack", 4, null);
        if (beat == KILL) { toll.animations().playOnce("death", 2, null); tollClip("dead"); }
        toll.model().setPosition(new Pos(place.x(), under ? -30 : 1, place.z()));
        if (beat < KILL) toll.model().setGlobalRotation(yaw(towards));
    }

    private void slam(Vec point, double radius, double weight) {
        Vec floor = point.withY(1);
        army.bowl(floor, radius);
        stage.onScreen(() -> {
            // No smoke: it would hang between the camera and what comes next.
            for (String layer : new String[]{Element.FIRE.glow, Element.FIRE.bits, Element.FIRE.sparks, Element.FIRE.flash, Element.FIRE.ring, StageEffects.DUST_RING})
                StageEffects.at(instance, layer, floor, weight);
            StageEffects.cogs(instance, floor.add(0, 1, 0), weight);
            StageEffects.ripple(instance, floor, radius + 2, 1.0, 1.1 * weight);
            GpuParticles.at(instance, "blow_fire", floor.add(0, 1, 0), 1, 0.8 * weight, null);
            StageEffects.debris(instance, floor, (int) (7 * weight));
        });
    }
}
