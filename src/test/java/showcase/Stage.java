package showcase;

import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.Entity;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.metadata.display.AbstractDisplayMeta;
import net.minestom.server.instance.Instance;
import net.minestom.server.instance.generator.Generator;
import net.minestom.server.timer.TaskSchedule;
import ca.atlasengine.multipart.GenericModel;
import ca.atlasengine.multipart.RenderMode;
import ca.atlasengine.multipart.animations.AnimationHandler;
import ca.atlasengine.multipart.animations.AnimationHandlerImpl;
import ca.atlasengine.multipart.animations.ModelAnimation;
import showcase.StageEffects.Element;

import java.util.ArrayList;
import java.util.List;

/**
 * One stage in the gear city, with everybody who is on it: the Boilermaw and its clockwork, the Gravewarden and its dead,
 * and what moves about in the city. It plays the story beat by beat when {@link Story} asks for it, and lends its creatures
 * to {@link Life} for the city's everyday life.
 */
public final class Stage {
    private static final List<String> CREATURES = List.of("boilermaw", "tinguard", "ticktick", "brassclaw", "bombard", "hootvalve",
            "gravewarden", "boneguard", "marrowhound", "tollkeeper", "palebow", "shroud");
    /** Everything on the stage: the two families, what moves about the city, and what stands in it. */
    public static final List<String> MODELS = java.util.stream.Stream.of(CREATURES.stream(), java.util.stream.Stream.of("orrery", "tram", "airship", "gravespike", "handcart", "musicbox"),
            City.props().stream().map(City.Prop::model)).flatMap(names -> names).distinct().map(name -> name + ".bbmodel").toList();
    /** The models with many instances on screen are compiled into the shaders. */
    public static final List<String> CROWD_MODELS = List.of("ticktick.bbmodel", "tinguard.bbmodel", "marrowhound.bbmodel", "boneguard.bbmodel");

    /** Owls and wraiths in the air. The first six are staged; the rest are owls, each with a wraith on its tail. */
    private static final int FLOCK = 16;

    /** The instances each model needs, for the pack builder: for the film, or for the city's everyday life, which borrows from it. */
    public static int instances(String model) { return Math.max(film(model), Life.count(model)); }

    /** Everyone on the field at once, and none to spare. */
    private static int film(String model) {
        return switch (model) {
            case "gravewarden.bbmodel" -> 1;
            case "boilermaw.bbmodel" -> 1 + Street.count(model);
            case "bombard.bbmodel", "palebow.bbmodel" -> 4 + CASTERS;
            case "hootvalve.bbmodel", "shroud.bbmodel" -> FLOCK;
            case "orrery.bbmodel" -> 1;
            case "tram.bbmodel" -> TRAMS;
            case "airship.bbmodel" -> AIRSHIPS;
            case "gravespike.bbmodel" -> SPIKES;
            case "handcart.bbmodel" -> 1;
            default -> CREATURES.contains(model.replace(".bbmodel", "")) ? StageArmy.count(model) : Math.max(1, (int) City.props().stream().filter(prop -> file(prop).equals(model)).count());
        };
    }
    static String file(City.Prop prop) { return prop.model().endsWith(".bbmodel") ? prop.model() : prop.model() + ".bbmodel"; }
    private static final int CASTERS = 6, TRAMS = 3, AIRSHIPS = 3, SPIKES = 14;

    private static final int BLEND = 6;
    private static final double EAST = -90, WEST = 90;   // yaw that faces +X and -X

    record Actor(GenericModel model, AnimationHandler animations, Pos home) {}

    /**
     * A flyer's own circuit of the battlefield: an ellipse it flies at its own speed, height and
     * direction, so no two flyers share a place or a heading. Every circuit crosses the duel.
     */
    private record Flight(Actor actor, double radiusX, double radiusZ, double height, double swell, double speed,
                          double phase, double tilt) {
        Vec at(double tick) {
            double angle = phase + tick * speed;
            double x = Math.cos(angle) * radiusX, z = Math.sin(angle) * radiusZ;
            double cos = Math.cos(tilt), sin = Math.sin(tilt);
            double y = height + Math.sin(angle * 2 + phase) * swell;
            return new Vec(x * cos - z * sin, y, x * sin + z * cos);
        }
    }

    private final Instance instance;
    final Sky sky;
    private final List<Actor> all = new ArrayList<>();
    private final List<Actor> guns = new ArrayList<>(), archers = new ArrayList<>();
    private StageArmy army;
    private Town town;
    private Street street;
    private final List<Flight> flyers = new ArrayList<>();
    private final List<Boolean> wraiths = new ArrayList<>();
    private final long[] lastBreath = new long[32];
    private Actor maw, warden;
    private Brawl brawl;
    private Entity camera;
    private int currentShot = -1;
    /** Ticks the client takes to glide the camera to each new position. */
    private static final int CAMERA_SMOOTHING = 3;
    private long tick;
    /** This beat of the battle. It is below zero while the dead climb out of the ground, before anybody moves. */
    private int now = -1;
    private Champion champion;

    public Stage(Instance instance) {
        this.instance = instance;
        sky = new Sky(instance);
    }

    /** Everything in its place and nobody to be seen. {@code seat}: where whoever watches is, and stays. */
    void startParked(Pos seat) {
        this.seat = seat;
        Lights.spawn(instance);
        // The clockwork comes from the west, out of the sunset; the dead from the east.
        maw = spawn("boilermaw.bbmodel", "idle", -7, 0, 0, EAST, 2.85f);
        warden = spawn("gravewarden.bbmodel", "idle", 7, 0, 0, WEST, 2.75f);
        for (int side = -1; side <= 1; side += 2) {
            Vec chimney = new Vec(side * 7, 57, 3);
            StageEffects.onBone(instance, "chimney", 3, maw.model(), "body", chimney, 1.4);
            StageEffects.onBone(instance, "chimney_sparks", 4, maw.model(), "body", chimney, 1.4);
        }
        brawl = new Brawl(this, instance, maw, warden);
        for (City.Prop prop : City.props()) spawn(file(prop), prop.clip(), prop.x(), prop.y() - 1, prop.z(), prop.yaw(), prop.scale());
        town = new Town(this, instance, this::spawn);
        street = new Street(this, instance, this::spawn);
        army = new StageArmy(instance, this::spawn, this::onScreen);
        champion = new Champion(this, army, instance, spawn("brassclaw.bbmodel", "idle", 0, -30, 0, EAST, Champion.SCALE),
                spawn("tollkeeper.bbmodel", "idle", 0, -30, 0, WEST, Champion.RIVAL_SCALE), HERO_PHASE, HERO_SPEED);
        // Cannon tortoises behind one army, archers behind the other, and more of both up on the terraces.
        for (int i = 0; i < 4 + CASTERS; i++) {
            double z = (i < 2 ? -1 : 1) * (i % 2 == 0 ? 9 : 19), x = 22, angle = (i - 4 - (CASTERS - 1) / 2.0) * 0.3;
            if (i >= 4) { x = Math.cos(angle) * 35.2; z = Math.sin(angle) * 35.2; }
            guns.add(spawn("bombard.bbmodel", "idle", -x, height(-x, z), z, EAST, 1.6f));
            archers.add(spawn("palebow.bbmodel", "idle", x, height(x, z), z, WEST, 1.35f));
        }

        // The staged flyers, each on its own circuit. The first six fly low and attack; the rest wheel overhead.
        // Every circuit takes the film's length or half of it. The phase nudges keep every flyer out of the
        // camera's view of the blows.
        double[] nudge = NUDGE;
        int film = 849;
        for (int i = 0; i < FLOCK; i++) {
            wraiths.add(!(i >= HERO && i % 2 == (i < 6 ? 1 : 0)));
            boolean hero = i == HERO, low = i < 6, owl = i >= HERO && i % 2 == (i < 6 ? 1 : 0);
            Actor flyer = spawn(owl ? "hootvalve.bbmodel" : "shroud.bbmodel", "walk", 0, 30, 0, 0, hero ? 2.4f : i == RIVAL ? 2.1f : low ? 1.7f : 1.9f);
            StageEffects.on(instance, owl ? "steam" : "wraith", 4, flyer.model(), new Vec(0, 1.6, 0), hero ? 1.6 : 1.3);
            if (hero) {   // the owl the camera follows: a tight, fast circuit that stays over the fighting
                flyers.add(new Flight(flyer, 22, 19, 11.5, 1.2, HERO_SPEED, HERO_PHASE, 0));
                continue;
            }
            if (i == RIVAL) {   // the wraith it goes on to: ahead of the owl, further out and lower
                flyers.add(new Flight(flyer, 28, 25, 9.5, 1.0, HERO_SPEED, HERO_PHASE + 0.33, 0));
                continue;
            }
            if (low) {   // wraiths that dive at the Boilermaw
                flyers.add(new Flight(flyer, 26 + i * 2.5, 11 + i * 1.5, 13 + i * 1.6, 3.5, (i % 2 == 0 ? 1 : -1) * 2 * Math.PI * 2 / film, i * 2.4 + (i < nudge.length ? nudge[i] : 0), i * 0.55));
                continue;
            }
            // Dogfights: an owl on every circuit, and a wraith close on its tail.
            int pair = i / 2 * 2, way = pair % 4 == 0 ? 1 : -1;
            flyers.add(new Flight(flyer, 22 + pair * 7 % 30, 20 + pair * 11 % 28, 17 + pair * 5 % 22, 2.4,
                    way * 2 * Math.PI / ROUND, pair * 2.4 - (owl ? 0 : way * 0.11), pair * 0.55));
        }
        GpuParticles.follow(instance, StageEffects.MOTES, 40, () -> new GpuParticles.Spot(new Vec(0, 7, 0), 1, 0, 1, null, null));

        camera = new Entity(EntityType.ITEM_DISPLAY);
        camera.setNoGravity(true);
        ((AbstractDisplayMeta) camera.getEntityMeta()).setPosRotInterpolationDuration(CAMERA_SMOOTHING);
        camera.setInstance(instance, new Pos(-30, 6, -20)).join();
        park(0, 1);
    }

    Actor spawn(String id, String animation, double x, double y, double z, double yaw, float scale) {
        GenericModel model = GenericModel.of(id);
        model.setRenderMode(RenderMode.AUTO);
        Pos home = new Pos(x, 1 + y, z);
        // Their teeth and eyes are small, and the films show the two leaders from afar.
        if (id.equals("boilermaw.bbmodel") || id.equals("gravewarden.bbmodel")) model.setDetailDistance(64);
        model.init(instance, home, scale);
        model.setGlobalRotation(yaw);
        AnimationHandler animations = new AnimationHandlerImpl(model);
        animations.setEffectHandler(GpuParticles::onEffect);
        animations.playRepeat(animation);
        Actor actor = new Actor(model, animations, home);
        all.add(actor);
        instance.getPlayers().forEach(model::addViewer);
        return actor;
    }

    /** A clip played once; the model brings its own particles. */
    void act(Actor boss, String clip) { act(boss, clip, BLEND); }

    void act(Actor boss, String clip, int blend) {
        boss.animations().playOnce(clip, blend, null);
    }

    private void update() {
        if (now >= hold) { held++; waited++; }
        else { tick++; now = (int) (tick % LENGTH) - INTRO; }
        for (int i = 0; i < flyers.size(); i++) {
            if (wraiths.get(i) && spirit(i, flyers.get(i))) continue;
            if (!wraiths.get(i) && town.perch(i, flyers.get(i).actor(), flyers.get(i).at(now + held), flyers.get(i).at(now + held + 1), now)) continue;
            fly(i, flyers.get(i));
            glide(i, flyers.get(i).actor(), now);
        }
        if (filming) film();

        int beat = now;
        sky.step(beat);
        if (filming && !instance.getPlayers().isEmpty()) Sky.ash(camera.getViewers(), camera.getPosition(), seat, beat);
        town.step(beat, held);
        street.step(beat + held);
        archers(beat);
        army.held = waited;
        army.step(beat);
        march(beat);
        brawl.step(beat);
        champion.step(beat);
        strafe(beat);
        switch (beat) {
            // The ground opens under it; the great pull comes 2.1 seconds into the clip, on FALL.
            case FALL - 42 -> { act(warden, "death", 9); onScreen(() -> Sounds.at(instance, Sounds.Cue.LEADER_DEATH, wardenChest(), 1)); StageEffects.hole(warden.model().getPosition(), 30 / 16.0 * 2.75, 95); }
            case FALL -> {
                warden.animations().playRepeat("dead", 1);   // what the clip blends into at its end: it stays down
                Point centre = ground(warden.model().getPosition());
                onScreen(() -> {
                    StageEffects.impact(instance, Element.SOUL, centre.add(0, 1.5, 0), 2.4, true);
                    StageEffects.ripple(instance, centre, 24, 1.1, 1.5);
                    StageEffects.debris(instance, centre, 16);
                });
                army.win(centre, beat);
            }
            case FALL - 16 -> act(maw, "roar");
            case FALL + 12 -> maw.animations().playRepeat(StageArmy.CHEER, BLEND);
            // Fire breaks out of it with the last blow.
            case Brawl.LAST_BLOW - 5, Brawl.LAST_BLOW + 2, Brawl.LAST_BLOW + 7 -> onScreen(() -> {
                Point body = wardenChest().add(0, (beat % 3 - 1) * 1.5, (beat % 5 - 2) * 0.8);
                StageEffects.at(instance, Element.SOUL.glow, body, 0.7);
                StageEffects.at(instance, Element.SOUL.bits, body, 0.7);
            });
            case FALL + 48 -> { warden.animations().stopOnce(0); warden.animations().playRepeat("idle"); }   // out of sight by now
            case FALL + 40 -> {   // it is gone, and the pit closes
                Point centre = ground(warden.model().getPosition());
                onScreen(() -> {
                    for (int i = 0; i < 5; i++)
                        StageEffects.at(instance, StageEffects.GEYSER, centre.add(Math.cos(i * 1.257) * 2.5, 0, Math.sin(i * 1.257) * 2.5), 1.6);
                    StageEffects.at(instance, Element.SOUL.glow, centre.add(0, 2, 0), 2.5);
                    Sounds.phase(instance, Sounds.Phase.VICTORY);
                });
                later(4, () -> warden.model().setPosition(warden.home().withY(-30)));
            }
            case FALL + 2, FALL + 60, FALL + 104 -> onScreen(() -> StageEffects.at(instance, StageEffects.VICTORY, ground(maw.model().getPosition()), 1.0));
            default -> {}
        }

        // The Boilermaw's guns and owls join in, one after another.
        for (int i = 0; i < guns.size(); i++) {
            if (beat == 1 - INTRO) guns.get(i).animations().playRepeat("life", 0);
            if (beat == Citizens.alarm(guns.get(i).home().x(), guns.get(i).home().z())) { guns.get(i).animations().playRepeat("idle", BLEND); act(guns.get(i), "alarm"); }
            if (beat == FALL + 24 + i * 11 % 37) guns.get(i).animations().playRepeat(StageArmy.CHEER, BLEND);
        }
        for (int i = 0; i < flyers.size(); i++) {
            if (wraiths.get(i)) continue;
            if (beat == 1 - INTRO) flyers.get(i).actor().animations().playRepeat(town.perched(i) ? "life" : "walk", 0);
            if (beat == FALL + 30 + i * 13 % 41) flyers.get(i).actor().animations().playRepeat(StageArmy.CHEER, BLEND);
        }

        // The guns and the archers never stop.
        if (beat > 40 && beat < FALL)
            for (int i = 0; i < guns.size(); i++)
                for (boolean brass : new boolean[]{true, false}) {
                    Actor shooter = (brass ? guns : archers).get(i);
                    int turn = beat + i * 13 + (brass ? 0 : 31), lead = brass ? 24 : 26;
                    // The camera comes right past these two behind the great Brassclaw: their smoke would fill the picture.
                    int began = beat - turn % 52;
                    if (brass && (i == 2 || i == 3) && began > 350 && began < 435) continue;
                    // And these two stand between the camera and the bosses while it looks over the Boilermaw's shoulder.
                    if (brass && shooter.home().x() < -20 && shooter.home().z() < -5 && shooter.home().z() > -22 && began > 445 && began < 552) continue;
                    if (turn % 52 == 0) {
                        shooter.animations().playOnce("attack", BLEND, null);
                    }
                    if (turn % 52 != lead || beat < 40 + lead) continue;
                    Point muzzle = bone(shooter, brass ? "barrel" : "bow", brass ? 0 : 4.7, brass ? 22 : 10.6, brass ? -16 : 0), target = army.target(beat / 13 + i, !brass);
                    onScreen(() -> {
                        if (brass) StageEffects.glint(instance, muzzle, 1.5);
                        StageEffects.bolt(instance, muzzle, target, brass);
                    });
                }
    }

    /** The beat of the pull that takes the dying Gravewarden down to its waist. */
    static final int FALL = 753 + Brawl.REEL;

    /** The bosses' entrances: the Boilermaw strides in behind its army, the Gravewarden climbs out of the ground. */
    private void march(int beat) {
        int arrive = 104, leap = 78;
        // He comes out of his palace into an empty square, looks to one side and the other, and then the ground shakes.
        Pos stand = maw.home().add(Brawl.WEST, 0, 0);
        if (beat == 1 - INTRO) { maw.animations().playRepeat("idle", 0); maw.model().setGlobalRotation(EAST); }
        if (beat <= KING_IN) maw.model().setPosition(stand.add(-17, 0, 0));
        if (beat == KING_IN) maw.animations().playRepeat("walk", BLEND);
        if (beat > KING_IN && beat <= KING_THERE) maw.model().setPosition(stand.add(-17 * (1 - (beat - KING_IN) / (double) (KING_THERE - KING_IN)), 0, 0));
        if (beat == KING_THERE) { maw.animations().playRepeat("idle", BLEND); act(maw, "life", 8); }
        if (beat >= KING_THERE && beat <= LOOKED) maw.model().setGlobalRotation(EAST - 24 * Math.sin((beat - KING_THERE) * Math.PI * 2 / (LOOKED - KING_THERE)));
        if (beat == LOOKED + 6) act(maw, "alarm");
        if (beat == -14) act(maw, "roar");
        // Won: he goes back to where he stood, and the monument comes up again in front of him.
        int back = FALL + 64, there = FALL + 172, turning = 20;
        if (beat == back) { from = maw.model().getPosition(); maw.animations().playRepeat("walk", BLEND); }
        if (beat > back && beat <= there) {
            // He turns round where he stands, walks, and turns round again once he is there: he never moves backwards.
            double t = Math.clamp((beat - back - turning) / (double) (there - back - 2 * turning), 0, 1);
            Pos to = maw.home().add(-12, 0, 0);
            double way = yawOf(new Vec(to.x() - from.x(), 0, to.z() - from.z())), start = maw.model().getGlobalRotation();
            maw.model().setPosition(from.add(to.sub(from).mul(stride(t))));
            maw.model().setGlobalRotation(start + Math.clamp(turn(start, beat > there - turning ? EAST : way), -9, 9));
        }
        if (beat == there) maw.animations().playRepeat(StageArmy.CHEER, BLEND);
        // The walk is 108 beats long, six steps, and stops just before the next foot comes down.
        if (beat == there) onScreen(() -> Sounds.at(instance, Sounds.Cue.WALK_BIG, ground(maw.model().getPosition()), 1));
        if (beat == there + 8 || beat == there + 76) onScreen(() -> Sounds.at(instance, Sounds.Cue.BRASS_ROAR, ground(maw.model().getPosition()).add(0, 8, 0), 1));
        if (beat == there + 1) maw.model().setGlobalRotation(EAST);
        // The other climbs out of the hole the monument went down, laughs at them all, and brings the sword down.
        if (beat == 1 - INTRO) { warden.animations().playRepeat("idle", 0); warden.model().setGlobalRotation(WEST); }
        Pos hole = warden.home().withX(0);
        if (beat < 1) warden.model().setPosition(hole.add(0, beat < RISE ? -30 : 0, 0));
        if (beat == RISE) warden.animations().playOnce("rise", 0, null);
        if (beat == RISE + 114) warden.animations().playOnce(StageArmy.CHEER, BLEND, null);
        if (beat == leap) act(warden, "smash");
        if (beat >= leap && beat <= arrive) {
            double t = (beat - leap) / (double) (arrive - leap);
            warden.model().setPosition(hole.add(0, 4 * 5 * t * (1 - t), 0));
        }
        if (beat == arrive) {
            Point centre = ground(swordTip());
            onScreen(() -> {
                StageEffects.impact(instance, Element.SOUL, centre, 1.5, true);
                StageEffects.ripple(instance, centre, 14, 1.0, 1.7);
                StageEffects.debris(instance, centre, 18);
                Sounds.sword(instance, centre);
            });
            brawl.open(beat);
        }
    }
    private Pos from;
    /** When the Boilermaw comes in, when he is there and has looked round, and when the Gravewarden climbs out in front of him. */
    static final int KING_IN = -570, KING_THERE = -425, LOOKED = -365, RISE = -256;

    /** The camera moves forward over the square, and the dead climb out in front of it, one after another: when this one does. */
    static int spawnBeat(double x, double z, long seed) {
        int own = (int) Math.floorMod(seed * 7, 9);
        for (int beat = SWEEP; beat < SWEPT; beat++) {
            Takes.View view = SQUARE.view(beat);
            double dx = view.target().x() - view.eye().x(), dz = view.target().z() - view.eye().z(), far = Math.hypot(dx, dz);
            double px = x - view.eye().x(), pz = z - view.eye().z(), ahead = (px * dx + pz * dz) / far, aside = (pz * dx - px * dz) / far;
            if (ahead > 8 && ahead < 11 + (beat - SWEEP) * 0.24 && Math.abs(aside) < ahead * 0.72) return beat + own;
        }
        return SWEEP + 12 + (int) Math.floorMod(seed * 37, (long) (SWEPT - SWEEP - 12));   // it never looks here
    }
    private static final int SWEEP = -122, SWEPT = -18;

    /** Uneven, like everything here. */
    private static final List<Integer> RAID = List.of(424, 431, 439, 452, 458, 471, 480);
    private static final List<Integer> STRAFE = List.of(318, 327, 341, 350, 368, 377, 391, 402);

    /** The followed flyer's attack run: it rakes the lines below with fire, and the ground goes up under it. */
    private void strafe(int beat) {
        if (RAID.indexOf(beat) >= 0) {
            Flight wraith = flyers.get(RIVAL);
            if (beat == RAID.getFirst() || beat == RAID.getLast()) act(wraith.actor(), "attack");
            Vec here = wraith.at(now), heading = wraith.at(now + 1).sub(here).withY(0).normalize(), inward = here.withY(0).normalize().mul(-1);
            Vec hit = here.add(heading.mul(10)).add(inward.mul(4)).withY(1), from = here.add(heading.mul(1.5)).add(0, 1.5, 0);
            StageEffects.bolt(instance, from, hit, false);
            later(11, () -> {
                StageEffects.impact(instance, Element.SOUL, hit, 1.0, true);
                StageEffects.ripple(instance, hit, 4, 1.0, 0.8);
                army.blast(hit, 3, now);
            });
        }
        if (STRAFE.indexOf(beat) >= 0) {
            Flight hero = flyers.get(HERO);
            Vec here = hero.at(now), heading = hero.at(now + 1).sub(here).withY(0).normalize();
            Vec hit = here.add(heading.mul(11)).withY(1), from = here.add(heading.mul(2)).add(0, 2, 0);
            StageEffects.bolt(instance, from, hit, true);
            later(12, () -> {
                StageEffects.impact(instance, Element.FIRE, hit, 1.15, true);
                StageEffects.ripple(instance, hit, 5, 1.0, 1.0);
                army.blast(hit, 4, now);
            });
        }
    }

    /** The Boilermaw's knuckles at the end of a punch. */
    Point mawFist(String bone, double x) {
        return bone(maw, bone, x, -3, 0);
    }

    Point mawFoot() { return bone(maw, "leg_l", 7.4, 0, -2); }

    void blast(Point centre, double radius) { army.blast(centre, radius, now); }

    Point mawChest() {
        return bone(maw, "body", 0, 32, -13);
    }

    /** The middle of the Gravewarden's body, where blows aimed at it land. */
    Point wardenChest() {
        return bone(warden, "chest", 0, 36, -5);
    }

    Point swordTip() {
        return bone(warden, "sword", -10, 15, -38);
    }

    /** Where a bone's point, given in Blockbench pixels, is in the world in the server's current pose. */
    private static Point bone(Actor actor, String bone, double x, double y, double z) {
        Point point = actor.model().getBonePoint(bone, new Vec(-x / 4, y / 4, z / 4));
        return point != null ? point : actor.home();
    }

    /** The ground under a point: the top of the floor the actors stand on. */
    static Point ground(Point point) {
        return new Vec(point.x(), 1, point.z());
    }

    /** Runs when the client draws the pose the server has now (GPU playback runs behind the server). */
    void onScreen(Runnable effect) {
        later(maw.model().getVisualLagTicks(), effect);
    }

    static void later(int ticks, Runnable action) {
        if (ticks <= 0) action.run();
        else MinecraftServer.getSchedulerManager().scheduleTask(action, TaskSchedule.tick(ticks), TaskSchedule.stop());
    }

    /** Every wraith on an owl's tail swings at it now and then, each pair at its own moments. */
    private void glide(int index, Actor flyer, int beat) {
        if (index < 6 || index % 2 == 0 || beat < 40 || beat > FALL) return;
        int at = (beat + index * 23) % 95;
        if (at == 0) flyer.animations().playOnce("attack", BLEND, null);
        if (at != 17) return;
        Actor owl = flyers.get(index - 1).actor();
        owl.model().setState("hit");
        owl.animations().playOnce("hit", 2, null);
        later(5, () -> owl.model().setState("normal"));
        Point there = owl.model().getPosition().add(0, 1.6, 0);
        onScreen(() -> StageEffects.clash(instance, false, there, 1.6));
    }

    /** When each wraith comes out of the ground, and when the ground calls it back. */
    private static int wakes(int index) { return -84 + index * 7 % 40; }
    private static int calls(int index) { return FALL + 26 + index * 13 % 72; }
    private static final int DIVE = 24;

    /** A wraith before it is up in the air, and after its master has fallen: true while it is not on its circuit. */
    private boolean spirit(int index, Flight flight) {
        GenericModel model = flight.actor().model();
        AnimationHandler animations = flight.actor().animations();
        int wake = wakes(index), call = calls(index);
        if (now < wake || now > call + DIVE + 58) {
            if (now == call + DIVE + 59) { animations.stopOnce(0); animations.playRepeat("walk", 0); }
            model.setPosition(flight.actor().home().withY(-40));
            return true;
        }
        if (now < wake + 74) {
            Vec pit = floor(flight.at(wake + 74), 30), sky = flight.at(now), way = flight.at(now + 1).sub(sky);
            if (now == wake) { model.setGlobalRotation(yawOf(way)); animations.playOnce("rise", 0, null); }
            double up = ease((now - wake - 26) / 48.0);
            Vec here = pit.lerp(sky, up);
            model.setPosition(new Pos(here.x(), 1 + here.y(), here.z()));
            if (up > 0) model.setGlobalRotation(yawOf(pit.lerp(flight.at(now + 1), ease((now - wake - 25) / 48.0)).sub(here)), -28 * Math.sin(Math.PI * up));
            return true;
        }
        if (now < call) return false;
        Vec from = flight.at(call), way = flight.at(call + 1).sub(from).withY(0).normalize(), pit = floor(from.add(way.mul(9)), 31);
        int since = now - call;
        if (since == 0) { animations.playOnce("hit", 2, null); model.setState("hit"); }
        if (since == 6) model.setState("normal");
        if (since == 5) { Point open = pit.add(0, 1, 0); onScreen(() -> { StageEffects.at(instance, "pit", open, 1.7); StageEffects.at(instance, StageEffects.GEYSER, open, 2.6); }); }
        if (since <= DIVE) {   // torn out of the air
            double t = since / (double) DIVE;
            Vec here = from.lerp(pit, t * (0.6 + 0.4 * t)).withY(lerp(from.y(), pit.y(), t * t * (1.6 - 0.6 * t)));
            model.setPosition(new Pos(here.x(), 1 + here.y(), here.z()));
            model.setGlobalRotation(yawOf(way) + 300 * t * t, -20 * Math.sin(Math.PI * t));
        }
        if (since == DIVE) {
            Point hit = pit.add(0, 1, 0);
            animations.playOnce("death", 2, null);
            onScreen(() -> { StageEffects.at(instance, StageEffects.DUST_RING, hit, 1.3); StageEffects.ripple(instance, hit, 4, 1.0, 0.9); });
        }
        if (since == DIVE + 43) animations.playRepeat("dead", 1);
        return true;
    }

    /** The floor under a place, no further out than this. */
    private static Vec floor(Vec place, double most) {
        double far = Math.hypot(place.x(), place.z()), in = far > most ? most / far : 1;
        double x = place.x() * in, z = place.z() * in;
        return new Vec(x, Math.max(0, height(x, z)), z);
    }

    /** The archers come up with the rest of the dead, and go down with them. */
    private void archers(int beat) {
        for (int i = 0; i < archers.size(); i++) {
            Actor archer = archers.get(i);
            int wake = spawnBeat(archer.home().x(), archer.home().z(), i), fall = StageArmy.taken(archer.home().x(), archer.home().z(), i);
            if (beat == 1 - INTRO) { archer.animations().stopOnce(0); sleep(archer.animations(), "idle"); archer.model().setPosition(archer.home().withY(-30)); }
            if (beat == wake) { archer.model().setPosition(archer.home()); since(archer.animations(), "idle", beat); archer.animations().playOnce("rise", 0, null); }
            if (beat == fall) archer.animations().playOnce("death", 3, null);
            if (beat == fall + 41) archer.animations().playRepeat("dead", 1);
            if (beat == fall + 50) archer.model().setPosition(archer.home().withY(-30));
        }
    }

    /** Places a flyer on its circuit, nose along the path. */
    private void pose(Flight flight, Vec center) {
        Vec here = flight.at(now + held), step = flight.at(now + held + 1).sub(here);
        double yaw = Math.toDegrees(Math.atan2(-step.x(), step.z()));
        double pitch = -Math.toDegrees(Math.atan2(step.y(), Math.hypot(step.x(), step.z())));
        GenericModel model = flight.actor().model();
        model.setPosition(new Pos(center.x() + here.x(), 1 + here.y(), center.z() + here.z()));
        model.setGlobalRotation(yaw, pitch * 0.6);
    }

    /** Moves a flyer along its circuit, banked into the turn; a low flyer breathes fire as it bears down on the Boilermaw. */
    private void fly(int index, Flight flight) {
        pose(flight, Vec.ZERO);
        Vec here = flight.at(now + held), step = flight.at(now + held + 1).sub(here);

        long beat = now;
        if (index >= HERO || tick - lastBreath[index] < 110 || beat < 100 || beat > 650) return;
        Vec toMaw = new Vec(maw.model().getPosition().x() - here.x(), 0, maw.model().getPosition().z() - here.z());
        double distance = toMaw.length();
        boolean bearingDown = distance > 14 && distance < 34
                && toMaw.normalize().dot(new Vec(step.x(), 0, step.z()).normalize()) > 0.93;
        if (!bearingDown) return;
        lastBreath[index] = tick;
        flight.actor().animations().playOnce("attack", BLEND, null);
        later(17, () -> {
            Point from = flight.actor().model().getPosition().add(0, 1.5, 0), chest = mawChest();
            onScreen(() -> StageEffects.bolt(instance, from, chest, false));
        });
    }

    /** The flyer the camera follows, and where on its circuit it starts. */
    private static final int HERO = 5, RIVAL = 4;
    private static final double HERO_PHASE = 2.795;
    private static final double[] NUDGE = {-1.4, -1.0, 1.0, -1.1, 0, 0, 0.3};
    /** Beats before the battle: a morning in the street, the attack there, the Boilermaw in the square, the monument going down, and the dead climbing out. */
    static final int INTRO = 1410;

    // Calm shots with cuts between them. Nothing follows a runner, shakes or sways, and nothing turns faster than about
    // six degrees a second: a camera that does makes people sick.
    /** The street: a morning among its people, and the attack there. */
    private static final Takes MORNING = new Takes();
    static { Street.morning(MORNING); }
    /** The square: the Boilermaw walks in, the monument goes down, the Gravewarden and his army climb out, and the clockwork charges in. */
    private static final Takes SQUARE = new Takes()
            .at(KING_IN + 2, 14, 8, -19, -20, 4, 0)
            .at(KING_THERE, 9, 7.5, -19, -14, 5, 0)
            .at(-340, 5, 8, -20.5, -7, 5, 0)
            .at(RISE - 6, 3, 7.5, -19.5, -1.5, 4.5, 0)
            .at(RISE + 48, 2.6, 6.8, -18, -0.8, 4.5, 0)
            .at(-140, 4, 6.8, -19, 0, 5.5, 0)
            // Sideways along the square, while his army comes up in front of us.
            .at(-75, 9, 8.5, -21.5, 8, 2.8, 0)
            .at(-20, 14, 9.5, -24, 13, 2.8, 0)
            .at(50, 13, 11, -26, 8, 3, 0)
            .at(130, 9, 12, -28, 1, 3, 0);
    /** The two leaders, the end of the Gravewarden, and the square coming back to life. */
    private static final Takes LEADERS = new Takes()
            .at(512, 3, 7, -19, 1, 4.5, 0)
            .at(640, 6, 6.8, -18.5, 1, 4.5, 0)
            .at(753, 8, 6.7, -18.8, 4.5, 4, 0)
            .at(FALL - 40, 11, 6.5, -18.6, 8.5, 3.8, 0)
            .at(FALL, 11.6, 6.8, -19.4, 8.5, 3.8, 0)
            .at(FALL + 77, 12, 7.5, -22.8, 2.5, 3.5, -1)
            .at(FALL + 202, 15, 9, -24, -4, 4, 0)
            .at(Street.SQUARE, 17, 10, -23.5, -5.5, 4, 0)
            // Up and back from the square, until the city stands round it.
            .at(Street.FEAST, 25, 18.5, -30, -9, 6, 0);
    /** The city celebrates: over the street, along the quay, from the lake, and the party on the bridge. */
    private static final Takes FEAST = new Takes(), QUAY = new Takes(), LAKE = new Takes(), HOME = new Takes();
    static { Street.feast(FEAST); Street.quay(QUAY); Street.lake(LAKE); Street.home(HOME); }
    static final int LENGTH = INTRO + Street.EVENING + 285;
    /** Where the camera is at the end. */
    static final Vec END = HOME.view(Street.EVENING + 285).eye();
    /** What flies and sails has its pace from this. */
    static final int ROUND = INTRO + 1230 + Brawl.REEL;

    // The film in slices, with somebody on foot between them: see Story. The first two come to rest at the height of
    // a player's eyes, where that player then stands; the third goes on to the end.
    static final Takes STREET, ARENA;
    /** A player's eyes over the ground. */
    static final double EYES = 1.62;
    static {
        Vec eye = Street.at(55, 0), far = Street.at(73, 0.3);
        STREET = MORNING.until(-985).at(-925, eye.x(), City.height(eye.x(), eye.z()) + EYES, eye.z(), far.x(), far.y() + 1.0, far.z()).still();
        ARENA = SQUARE.until(-70).at(54, 13.5, EYES, -22.5, 5, 3, 0).still();
    }
    private static final List<Takes> SLICES = List.of(STREET, ARENA, LEADERS, FEAST, QUAY, LAKE, HOME);

    private void film() {
        var meta = (AbstractDisplayMeta) camera.getEntityMeta();
        int shot = 0;
        while (shot < SLICES.size() - 1 && now >= SLICES.get(shot + 1).from()) shot++;
        // A cut: the camera entity normally glides between positions, which would turn it into a swoop across the city.
        if (shot != currentShot || now == 1 - INTRO) {
            meta.setPosRotInterpolationDuration(shot != currentShot ? 0 : smoothing);
            currentShot = shot;
        } else if (meta.getPosRotInterpolationDuration() != smoothing) meta.setPosRotInterpolationDuration(smoothing);
        Takes.View view = SLICES.get(shot).view(now);
        show(view.eye(), view.target());
    }

    private void show(Vec eye, Vec target) {
        Vec look = target.sub(eye);
        float pitch = (float) -Math.toDegrees(Math.atan2(look.y(), Math.hypot(look.x(), look.z())));
        camera.teleport(new Pos(eye.x(), 1 + eye.y() - sunk, eye.z(), (float) yawOf(look), pitch));
    }

    /** The owl's circuit: two wide rounds a film, so that following it is an easy turn. */
    private static final double HERO_SPEED = 2 * Math.PI * 2 / 849;
    private static double yawOf(Vec look) { return Math.toDegrees(Math.atan2(-look.x(), look.z())); }
    private static double turn(double from, double to) { return ((to - from) % 360 + 540) % 360 - 180; }

    /** From 0 to 1 with no jolt at either end. */
    private static double ease(double t) {
        t = Math.max(0, Math.min(1, t));
        return t * t * t * (t * (6 * t - 15) + 10);
    }

    /** From 0 to 1 at an even pace, but for the first and the last sixth. */
    private static double stride(double t) {
        double e = 1 / 6.0;
        return (t < e ? t * t / (2 * e) : t > 1 - e ? 1 - e - (1 - t) * (1 - t) / (2 * e) : t - e / 2) / (1 - e);
    }

    private static double smooth(double t) {
        t = Math.max(0, Math.min(1, t));
        return t * t * (3 - 2 * t);
    }

    private static double lerp(double a, double b, double t) {
        return a + (b - a) * t;
    }

    // ---------------------------------------------------------------- one round of the film, when a story asks for it: see Story

    /** Where those who watch are while it is on. */
    private Pos seat;
    /** Off while somebody walks about in it. */
    private boolean filming = true;
    /** The beat it waits at, and for how long it has. What flies and what goes on in the street does not wait. */
    private int hold = Integer.MAX_VALUE, held, waited;
    /** What a creature was doing when it was put away. */
    private record Rest(Pos at, double yaw, String clip) {}
    private final java.util.Map<Actor, Rest> away = new java.util.HashMap<>();
    private final java.util.Set<Actor> lent = new java.util.HashSet<>();

    /** Only the city, without anybody of the film: its props, the monument, the trams and the airships. */
    void startCity() {
        city = true;
        Lights.spawn(instance);
        for (City.Prop prop : City.props()) spawn(file(prop), prop.clip(), prop.x(), prop.y() - 1, prop.z(), prop.yaw(), prop.scale());
        town = new Town(this, instance, this::spawn);
    }
    private boolean city;
    boolean fights() { return !city; }

    /** Somebody walks about in it, or watches it through the camera. */
    void filming(boolean on) { filming = on; if (on) currentShot = -1; Sounds.camera(instance, on ? camera : null); }
    /** How far the camera is below the place its picture is taken from, and how many ticks it takes to get anywhere: see Eyes. */
    private double sunk;
    private int smoothing = CAMERA_SMOOTHING;
    void sink(double down) { sunk = down; smoothing = down > 0 ? 1 : CAMERA_SMOOTHING; }
    /** It goes on as far as this beat, and waits there. */
    void hold(int beat) {
        hold = beat;
        if (waited > 0) army.resync(now);
        waited = 0;
    }
    /** The beat of the street, which never waits. */
    int street() { return now + held; }
    /** Straight on to this beat, if it is not there yet. Nobody may be looking. */
    void skipTo(int beat) { if (now < beat) { tick += beat - now; now = beat; } }
    /** It goes on. Nobody may be looking: what did not wait goes back to its place. */
    void resume() { hold = Integer.MAX_VALUE; held = waited = 0; street.leave(); army.resync(now); }
    /** The attack begins now, for somebody who stands there. */
    void strike(Pos player) { street.strike(now + held, player); }

    Entity camera() { return camera; }
    /** Where the film is: 0 is the first blow of the battle. */
    int beat() { return now; }
    /** How far one of the creatures reaches from where it stands; 0 for what is no creature. */
    static double width(Actor actor) { return width(actor.model().getId(), actor.model().getGlobalScale()); }
    static double width(String model, double scale) {
        return scale * switch (model) {
            case "ticktick.bbmodel", "tinguard.bbmodel", "marrowhound.bbmodel", "boneguard.bbmodel", "palebow.bbmodel" -> 0.35;
            case "brassclaw.bbmodel", "tollkeeper.bbmodel", "bombard.bbmodel" -> 0.6;
            case "boilermaw.bbmodel", "gravewarden.bbmodel" -> 0.8;
            default -> 0;
        };
    }
    List<Actor> actors() { return all; }

    /** Puts the film's creatures under the floor, where they cost nothing, over some ticks: called with {@code ticks - 1}, and so on down to 0. What belongs to the city stays: its props, the monument, the trams and the airships. */
    void park(int left, int ticks) {
        var city = new java.util.HashSet<>(List.of("orrery.bbmodel", "tram.bbmodel", "airship.bbmodel"));
        for (City.Prop prop : City.props()) city.add(file(prop));
        for (int i = left; i < all.size(); i += ticks) {
            Actor actor = all.get(i);
            if (city.contains(actor.model().getId()) || away.containsKey(actor)) continue;
            actor.animations().stopOnce(0);
            away.put(actor, new Rest(actor.model().getPosition(), actor.model().getGlobalRotation(), actor.animations().getRepeating()));
            actor.model().setState("normal");
            hide(actor);
        }
        if (left > 0) return;
        town.rest();
        sky.clear();
        filming = true; hold = Integer.MAX_VALUE; held = waited = 0; sink(0);
    }

    /** Starts a clip so that it is where it would be if it had run since the film's first tick; nobody saw it until now. */
    static void since(AnimationHandler animations, String clip, int beat) {
        animations.playRepeat(clip, 0);
        ModelAnimation running = animations.getAnimation(clip);
        running.seek(Math.floorMod(beat - 1 + INTRO, Math.max(1, running.animationTime())) / 20.0);
    }
    /** Under the floor it holds still, and costs nothing. */
    static void sleep(AnimationHandler animations, String clip) {
        animations.playRepeat(clip, 0);
        animations.playRepeat(clip, AnimationHandler.AnimationDirection.PAUSE);
    }
    /** So many begin on the film's first tick that they are spread over the four it is still black for. */
    static final int LATE = 4;

    static void hide(Actor actor) {
        actor.model().setPosition(actor.model().getPosition().withY(-30));
        actor.animations().playRepeat("idle", AnimationHandler.AnimationDirection.PAUSE);
    }

    /** One of those who are put away, for a part in the city's everyday life; a new one if the film has none left like it. */
    Actor borrow(String id, String animation, double x, double y, double z, double yaw, float scale) {
        for (Actor actor : all)
            if (away.containsKey(actor) && actor.model().getId().equals(id) && actor.model().getGlobalScale() == scale && lent.add(actor)) return actor;
        return spawn(id, animation, x, y, z, yaw, scale);
    }

    /**
     * Everybody back to where the film had them, and the camera to where it begins; the next {@link #step} is its first tick.
     * In the dark over some ticks, as it is far too much for one: called with {@link #REWIND}, and so on down to 0.
     */
    static final int REWIND = 5;
    private List<Actor> resting = List.of();
    void rewind(int left) {
        if (left == REWIND) {
            resting = List.copyOf(away.keySet());
            army.deal();
            for (Actor actor : resting) if (army.casts(actor.model()) || street.casts(actor)) away.remove(actor);   // still asleep: the first ticks of the film wake those who are up then
        }
        for (int i = left; i < resting.size(); i += REWIND + 1) {
            Actor actor = resting.get(i);
            Rest rest = away.remove(actor);
            if (rest == null) continue;
            actor.animations().stopOnce(0);
            actor.model().setPosition(rest.at);
            actor.model().setGlobalRotation(rest.yaw);
            actor.animations().playRepeat(rest.clip, 0);
        }
        if (left > 0) return;
        resting = List.of();
        currentShot = -1; now = -INTRO;
        tick = Math.ceilDiv(tick, LENGTH) * (long) LENGTH;
        Takes.View first = MORNING.view(1 - INTRO);
        show(first.eye(), first.target());
    }

    /** One tick of the film; false when that was its last. */
    boolean step() {
        update();
        return tick % LENGTH != LENGTH - 1;
    }

    /** The trams and the airships go on between two films, from where the last one left them. */
    void cruise(long ticks) { Sounds.phase(instance, Sounds.Phase.CITY); town.sail(Math.ceilDiv(tick, LENGTH) + ticks / (double) ROUND); }

    /** The world of the film: the gear city. */
    public static Generator terrain() { return City.generator(); }

    /** The film's dimension, with a sky of its own. */
    public static net.minestom.server.registry.RegistryKey<net.minestom.server.world.DimensionType> dimension() { return Sky.dimension(); }

    /** Height of the ground at a place, above the plaza. */
    static double height(double x, double z) {
        return City.height(x, z);
    }

    /** Places the crowd keeps clear: the duel, the sorcerers, the columns, and under the low cameras. */
    static boolean reserved(double x, double z, double room) {
        if (Math.abs(z) < 7 + room && x > -15 - room && x < 37 + room) return true;
        for (int i = -19; i <= 19; i++) if ((Math.abs(i) == 9 || Math.abs(i) == 19) && Math.hypot(Math.abs(x) - 23, z - i) < 3 + room) return true;
        if (Math.abs(Math.hypot(x, z) - 35.2) < 1.5 + room && Math.abs(z) < 26) return true;
        if (Math.hypot(x - 4.7, z - 16.9) < 2.5 + room || Math.hypot(x + 13, z + 13) < 2.5 + room) return true;   // the champions
        if (Math.hypot(x, z) + room > StageArmy.PLAZA || City.blocked(x, z, room)) return true;
        double[][] paths = {{23, -20, 8, -20}, {8, -20, -12, -17}, {-15, -15.5, -8, -21}, {8, -18, 9, -24}, {9, -24, 23, -18}};
        for (double[] p : paths) {
            double dx = p[2] - p[0], dz = p[3] - p[1], t = Math.max(0, Math.min(1, ((x - p[0]) * dx + (z - p[1]) * dz) / (dx * dx + dz * dz)));
            if (Math.hypot(x - p[0] - dx * t, z - p[1] - dz * t) < 1.5 + room * 1.3) return true;
        }
        return false;
    }
}
