package showcase;

import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.instance.Instance;
import showcase.StageEffects.Element;

import java.util.ArrayList;
import java.util.List;

/** The city's moving parts: the monument that goes under and comes back, trams, airships, owls on the lamps, and the spikes the dead bring with them. */
final class Town {
    private static final double[][] SPIKES = {{17, 38}, {31, 31}, {41, 17}, {43, -4}, {38, -22}, {27, -36}, {8, -44}, {-12, -43}, {-29, -34}, {-41, -18}, {-43, 5}, {-37, 24}, {-22, 38}, {-3, 44}};
    /** When the monument begins to shake, sinks, and is back. */
    private static final int SHAKE = Stage.RISE - 100, SINK = Stage.RISE - 70, SUNK = Stage.RISE - 14, BACK = Stage.FALL + 186, STANDS = BACK + 62;
    private static final double DEEP = 16;

    private record Ship(Stage.Actor actor, double radius, double height, double phase, double turns) {}

    private final Stage stage;
    private final Instance instance;
    private final Stage.Actor orrery;
    private final List<Ship> ships = new ArrayList<>();
    private final List<Stage.Actor> spikes = new ArrayList<>();
    private final List<Vec> perches = new ArrayList<>();

    Town(Stage stage, Instance instance, StageArmy.Spawner spawner) {
        this.stage = stage; this.instance = instance;
        orrery = spawner.spawn("orrery.bbmodel", "turn", 0, 0, 0, 90, 1);
        for (int i = 0; i < Stage.instances("tram.bbmodel"); i++)
            ships.add(new Ship(spawner.spawn("tram.bbmodel", "run", 0, 30, 0, 0, 1), City.CHANNEL_RADIUS, City.CHANNEL_Y - 1, i * Math.PI * 2 / 3 + 0.5, 1));
        // The airships take three films to go round, and never stop or go back when one starts over.
        int fleet = Stage.instances("airship.bbmodel");
        for (int i = 0; i < fleet; i++)
            ships.add(new Ship(spawner.spawn("airship.bbmodel", "fly", 0, 60, 0, 0, 1.5f), 100, 64, 0.62 + i * Math.PI * 2 / fleet, 1.0 / fleet));
        if (stage.fights()) for (double[] at : SPIKES) spikes.add(spawner.spawn("gravespike.bbmodel", "idle", at[0], -30, at[1], at[0] * 7, 1.3f));
        for (City.Prop prop : City.props())
            if (prop.model().startsWith("lamp") && Math.hypot(prop.x(), prop.z()) < 62) perches.add(new Vec(prop.x(), prop.y() + 3.55 * prop.scale(), prop.z()));
    }

    private int films, before = -Stage.INTRO;

    /** {@code held}: how long the film has waited where it is. What flies does not wait. */
    void step(int beat, int held) {
        if (beat < before) films++;
        before = beat;
        sail(films + (beat + held + Stage.INTRO) / (double) Stage.ROUND);
        monument(beat);
        spikes(beat);
    }

    /** The trams and airships, this many films after the first began. */
    void sail(double along) {
        for (Ship ship : ships) {
            double angle = ship.phase + along * ship.turns * Math.PI * 2, way = Math.signum(ship.turns);
            ship.actor.model().setPosition(new Pos(Math.cos(angle) * ship.radius, 1 + ship.height, Math.sin(angle) * ship.radius));
            ship.actor.model().setGlobalRotation(Math.toDegrees(Math.atan2(Math.sin(angle) * way, Math.cos(angle) * way)));
        }
    }

    private void spikes(int beat) {
        for (int i = 0; i < spikes.size(); i++) {
            Stage.Actor spike = spikes.get(i);
            int wake = -150 + i * 37 % 110, gone = StageArmy.taken(SPIKES[i][0], SPIKES[i][1], i);
            Pos there = spike.home().withY(1 + Stage.height(SPIKES[i][0], SPIKES[i][1]));
            if (beat == 1 - Stage.INTRO) { spike.animations().stopOnce(0); Stage.sleep(spike.animations(), "idle"); spike.model().setPosition(there.withY(-30)); }
            if (beat == wake) {
                spike.model().setPosition(there);
                Stage.since(spike.animations(), "idle", beat);
                spike.animations().playOnce("rise", 0, null);
                stage.onScreen(() -> StageEffects.at(instance, "pit", there, 1.2));
            }
            if (beat == gone) spike.animations().playOnce("sink", 2, null);
            if (beat == gone + 28) spike.model().setPosition(there.withY(-30));
        }
    }

    /** As it stands between two films. */
    void rest() {
        orrery.animations().playRepeat("turn", 10);
        orrery.model().setPosition(new Pos(0, 1, 0));
    }

    private void monument(int beat) {
        if (beat == 1 - Stage.INTRO) orrery.animations().playRepeat("turn", 0);
        if (beat == SHAKE) orrery.animations().playRepeat("shake", 8);
        if (beat == BACK + 30) orrery.animations().playRepeat("turn", 10);
        double down = beat < SINK || beat >= STANDS ? 0 : beat < SUNK ? fall((beat - SINK) / (double) (SUNK - SINK)) : beat < BACK ? 1 : 1 - rise((beat - BACK) / (double) (STANDS - BACK));
        double shake = beat >= SHAKE && beat < SUNK ? Math.min(1, (beat - SHAKE) / 30.0) * 0.12 : beat >= BACK && beat < STANDS ? 0.05 * down : 0;
        orrery.model().setPosition(new Pos(shake * Math.sin(beat * 2.1), 1 - DEEP * down, shake * Math.cos(beat * 1.7)));
        Vec floor = new Vec(0, 1, 0);
        if (beat >= SHAKE && beat < SUNK && (beat - SHAKE) % 13 == 0) {
            double strength = Math.min(1, (beat - SHAKE + 20) / 60.0);
            stage.onScreen(() -> {
                StageEffects.ripple(instance, floor, 7 + 9 * strength, 1.1, 0.35 + 0.6 * strength);
                StageEffects.at(instance, StageEffects.DUST_RING, floor, 1 + strength);
                Sounds.at(instance, Sounds.Cue.RUMBLE, floor, strength);
            });
        }
        if (beat == SINK - 7) StageEffects.hole(floor, 30 / 16.0 * 2.75, 7 + (Stage.RISE - SINK) + 122);   // the globe's hole, then the Gravewarden's
        if (beat == SINK) stage.onScreen(() -> {
            StageEffects.at(instance, "pit_globe", floor, 2.75);
            // Gone as soon as the Gravewarden's own hole has opened over it: closing under it, its light would show.
            GpuParticles.until(instance, "globe_hole", floor, 2.75, Stage.RISE - SINK + 22);
            StageEffects.debris(instance, floor, 14);
        });
        if (beat == SINK + 34 || beat == SUNK) stage.onScreen(() -> {
            for (int i = 0; i < 6; i++) StageEffects.at(instance, StageEffects.GEYSER, floor.add(Math.cos(i * 1.047) * 4, 0, Math.sin(i * 1.047) * 4), 1.7);
        });
        if (beat == SUNK) stage.onScreen(() -> {
            StageEffects.impact(instance, Element.SOUL, floor.add(0, 1, 0), 2, true);
            StageEffects.ripple(instance, floor, 26, 1.2, 1.2);
        });
        if (beat >= BACK && beat < STANDS && (beat - BACK) % 10 == 0) stage.onScreen(() -> StageEffects.vents(instance, floor, 5));
        if (beat == STANDS) stage.onScreen(() -> {
            StageEffects.ripple(instance, floor, 18, 1.2, 0.7);
            StageEffects.impact(instance, Element.FIRE, floor.add(0, 7, 0), 1.6, false);
            StageEffects.cogs(instance, floor.add(0, 9, 0), 2.2);
            StageEffects.at(instance, StageEffects.VICTORY, floor, 1.4);
        });
    }

    private static double fall(double t) { return t * t * (0.55 + 0.45 * t); }
    private static double rise(double t) { return t * t * (3 - 2 * t); }

    /** The owls that sit on lamps before the attack, by their number in the flock. */
    boolean perched(int index) { return index >= 6 && index / 2 - 3 < perches.size(); }

    /** An owl on its lamp, and on its way from there to its place in the sky. */
    boolean perch(int index, Stage.Actor owl, Vec sky, Vec next, int beat) {
        if (!perched(index)) return false;
        Vec here = perches.get(index / 2 - 3);
        int off = Citizens.alarm(here.x(), here.z()) + index % 5 * 2, up = 24, there = off + 95;
        if (beat >= there || beat < off + up) {
            if (beat >= there) return false;
            owl.model().setPosition(new Pos(here));
            if (beat == 1 - Stage.INTRO || beat == off) owl.model().setGlobalRotation(Citizens.yaw(-here.x(), -here.z()));
            if (beat == off) { owl.animations().playRepeat("walk", 2); owl.animations().playOnce("takeoff", 2, null); }
            return true;
        }
        double t = (beat - off - up) / (double) (there - off - up), k = t * t * (3 - 2 * t);
        Vec to = sky.add(0, 1, 0), at = here.lerp(to, k), then = here.lerp(next.add(0, 1, 0), Math.min(1, k + 0.02)).sub(at);
        owl.model().setPosition(new Pos(at));
        double yaw = Citizens.yaw(then.x(), then.z()), old = owl.model().getGlobalRotation(), turn = ((yaw - old) % 360 + 540) % 360 - 180;
        owl.model().setGlobalRotation(old + turn * (0.12 + 0.88 * k * k));
        return true;
    }
}
