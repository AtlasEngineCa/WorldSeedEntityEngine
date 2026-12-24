package showcase;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.sound.SoundStop;
import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.Entity;
import net.minestom.server.entity.Player;
import net.minestom.server.instance.Instance;
import net.minestom.server.network.packet.server.play.SoundEffectPacket;
import net.minestom.server.sound.SoundEvent;
import net.minestom.server.timer.ExecutionType;
import net.minestom.server.timer.TaskSchedule;
import ca.atlasengine.multipart.GenericModel;
import ca.atlasengine.multipart.animations.AnimationEffect;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentHashMap;

import static net.kyori.adventure.sound.Sound.Source.AMBIENT;
import static net.kyori.adventure.sound.Sound.Source.BLOCK;
import static net.kyori.adventure.sound.Sound.Source.HOSTILE;
import static net.kyori.adventure.sound.Sound.Source.MUSIC;

/**
 * What is heard. Effects and clips name what happens, {@link #HEARD} says how it sounds, and at the end of each tick every
 * listener is sent the few sounds that matter most where they are. The events are in {@code assets/wsee/sounds.json} of the
 * pack template: files of our own, and files every client has. All are mono, as the client places only those in the world.
 * One song goes on under all of it, see {@link #song}.
 */
final class Sounds {
    /**
     * An event in sounds.json, by its name in lower case. {@code weight}: 0 is one of a crowd, 1 somebody's own moment,
     * 2 a large one, 3 always heard. {@code gap}: ticks until the same listener hears it again; for one of a crowd up to twice
     * as many, so that many feet do not add up to a fast, even beat.
     */
    enum Cue {
        STEP_TIN(BLOCK, 0, 8), STEP_KNIGHT(BLOCK, 1, 6), EARTH_KNIGHT(BLOCK, 1, 6), GEAR_KNIGHT(BLOCK, 2, 6), PUFF(BLOCK, 0, 160), WALK(BLOCK, 0, 0), WALK_BONE(BLOCK, 0, 0), SCUTTLE(BLOCK, 0, 0), SNICKER(BLOCK, 2, 20), WALK_BIG(BLOCK, 2, 8), STEP_BONE(HOSTILE, 0, 8), STEP_PAW(HOSTILE, 0, 11), STEP_CRAB(BLOCK, 0, 10), STEP_BOSS(BLOCK, 2, 3), STEP_GRAVE(HOSTILE, 2, 3), SCRAPE(BLOCK, 1, 30),
        STEAM(BLOCK, 0, 50), STEAM_BIG(BLOCK, 1, 24), HAMMER(BLOCK, 0, 3),
        PIT(HOSTILE, 1, 3), PIT_OPEN(HOSTILE, 3, 10), GEYSER(HOSTILE, 1, 4), GROWL(HOSTILE, 0, 9), HOUND_HURT(HOSTILE, 0, 5),
        SWING(HOSTILE, 0, 7), CLASH_BRASS(HOSTILE, 1, 6), CLASH_DEAD(HOSTILE, 1, 6), FALL_TIN(HOSTILE, 0, 5), FALL_BONE(HOSTILE, 0, 5), CANNON(HOSTILE, 1, 4), BOW(HOSTILE, 0, 4),
        SHELL(HOSTILE, 1, 4), ARROW(HOSTILE, 0, 4), DEBRIS(BLOCK, 1, 4),
        WHOOSH(HOSTILE, 2, 3), FIST(HOSTILE, 3, 0), SWORD(HOSTILE, 3, 0), BODY(HOSTILE, 2, 2), MEET(HOSTILE, 3, 0), WARD(HOSTILE, 3, 0), SLAM_FIRE(HOSTILE, 2, 3), SLAM_SOUL(HOSTILE, 2, 3),
        SWORD_GROUND(HOSTILE, 3, 0), PROP(HOSTILE, 3, 0), THUNDER(HOSTILE, 3, 0), FINAL_BLOW(HOSTILE, 3, 0), HURT_GRAVE(HOSTILE, 2, 5), LEADER_DEATH(HOSTILE, 3, 0), COLLAPSE(HOSTILE, 3, 0),
        LAUGH(HOSTILE, 3, 10), CACKLE(HOSTILE, 3, 10), SCREAM(HOSTILE, 3, 10), ROAR(HOSTILE, 3, 10), CRY(HOSTILE, 2, 12), BRASS_ROAR(HOSTILE, 3, 10),
        BOW_DRAW(HOSTILE, 0, 9), SHROUD_HURT(HOSTILE, 0, 10),
        BARK(HOSTILE, 0, 12), HOUND_DEATH(HOSTILE, 0, 10),
        SPLASH(BLOCK, 1, 0), FLOP(BLOCK, 1, 0), MUNCH(BLOCK, 1, 0), GLASS_SET(BLOCK, 1, 0), SHATTER(BLOCK, 1, 0), ROLL(BLOCK, 1, 0),
        STRIKE(BLOCK, 1, 3),
        APPLAUSE(BLOCK, 1, 6), CONFETTI(BLOCK, 1, 4),
        RUMBLE(BLOCK, 2, 6), FIREWORK(BLOCK, 1, 4), SPARKLE(BLOCK, 1, 4);

        final Key key = Key.key("wsee", name().toLowerCase(Locale.ROOT));
        final SoundEvent event = SoundEvent.of(key, null);
        final Sound.Source source; final int weight, gap;
        /** How far it is heard, in blocks. */
        final double far;
        Cue(Sound.Source source, int weight, int gap) {
            this.source = source; this.weight = weight; this.gap = gap;
            far = Pack.EVENTS.getAsJsonObject(key.value()).getAsJsonArray("sounds").get(0).getAsJsonObject().get("attenuation_distance").getAsDouble();
        }
        private static final Cue[] ALL = values();
    }
    private static final class Pack {
        static final JsonObject EVENTS;
        static {
            try { EVENTS = JsonParser.parseString(Files.readString(Path.of("src/test/resources/resourcepack_template/assets/wsee/sounds.json"))).getAsJsonObject(); }
            catch (IOException e) { throw new UncheckedIOException(e); }
        }
    }

    /** The parts of the demo that sound different. */
    enum Phase {
        MORNING, ATTACK(true), RUN, ARENA(true),
        /** The two leaders against each other: nothing of the armies around them is heard. */
        BATTLE(true),
        /** From just before the last blow; from that blow on; from the moment the ground has taken the Gravewarden. */
        LAST_STAND(true), STRUCK(true), VICTORY,
        PARTY, CITY;
        /** The dead come in, or there is a fight: all of it is heard. In the others it is the moments that matter, and hardly anything between them. */
        final boolean fight;
        Phase() { this(false); }
        Phase(boolean fight) { this.fight = fight; }
        boolean duel() { return this == BATTLE || this == LAST_STAND || this == STRUCK; }
    }
    /** Effects of the stage that come from the two leaders. */
    private static final Set<String> OF_THE_DUEL = Set.of("ward", "meet", "skid", "vent", "geyser", "pit", "pit_globe", "victory");

    // ---------------------------------------------------------------- what sounds how

    /** Each cue, and the effects it goes with: a creature's by model and number, as in its clips, or one of the stage's. {@code *}: louder or softer. */
    private static final String TABLE = """
            STEP_TIN tinguard_1*0.8 tinguard_3 tinguard_10 tinguard_25*1.5 tinguard_27*1.5 tinguard_28*1.5 tinguard_45 tinguard_47*2 tinguard_50 ticktick_1*0.6
            STEP_BONE boneguard_2 boneguard_4 boneguard_5 boneguard_6 boneguard_29 palebow_4 palebow_5 tollkeeper_1*1.6 tollkeeper_3*1.8
            STEP_PAW marrowhound_0 marrowhound_2 marrowhound_3
            STEP_CRAB brassclaw_3 brassclaw_6 bombard_3 bombard_4 charge*1.6
            STEP_BOSS boilermaw_11*1.5 boilermaw_12*1.5
            STEP_GRAVE gravewarden_0*1.5 gravewarden_1*1.5 gravewarden_6*1.5 gravewarden_43*1.5 gravewarden_44*1.5 gravewarden_46*1.5
            SCRAPE skid gravewarden_5*0.5
            STEAM tinguard_0*0.6 tinguard_2*0.6 tinguard_51*0.6 hootvalve_0 hootvalve_1 hootvalve_17 brassclaw_0 bombard_0 kiosk_0 kiosk_1 kiosk_2 pump_0 pump_1 pump_2 workshop_2 ticktick_24 ticktick_25 clock_0 clockpost_0
            STEAM_BIG vent boilermaw_21*0.5 boilermaw_26*0.5 boilermaw_40 boilermaw_71 orrery_11*0.7
            HAMMER tinguard_31 tinguard_32 tinguard_33 workshop_0*0.8 workshop_1*0.8
            PIT pit boneguard_20 marrowhound_19 gravespike_0 tollkeeper_23
            PIT_OPEN pit_globe gravewarden_29 gravewarden_38 gravewarden_39*0.6
            GEYSER geyser
            GROWL marrowhound_23*1.3 marrowhound_3*0.6 marrowhound_1*0.5
            HOUND_HURT marrowhound_8
            SWING tinguard_6 boneguard_7 ticktick_4 marrowhound_5 tollkeeper_4*1.6 brassclaw_9*1.6 hootvalve_3 shroud_3
            CLASH_BRASS clash_brass boneguard_10*0.8 palebow_11*0.8 tollkeeper_9
            CLASH_DEAD clash_dead tinguard_11*0.8 ticktick_8*0.8 brassclaw_15 hootvalve_6*0.8 bombard_18
            FALL_TIN tinguard_19 ticktick_12 brassclaw_22*1.5 hootvalve_11 bombard_23
            FALL_BONE boneguard_13 marrowhound_13 palebow_18 tollkeeper_13*1.5
            CANNON bombard_12
            BOW palebow_8
            SHELL shell_0 shell_1 shell_2 shell_3 shell_4 shell_5
            ARROW arrow_0 arrow_1 arrow_2 arrow_3 arrow_4 arrow_5
            BOW_DRAW palebow_6
            SHROUD_HURT shroud_6
            BARK marrowhound_4 marrowhound_15 marrowhound_16
            HOUND_DEATH marrowhound_11
            DEBRIS boneguard_26*0.6 marrowhound_26*0.6
            SLAM_SOUL tollkeeper_5*0.45
            SLAM_FIRE brassclaw_10*0.4
            WHOOSH boilermaw_16 boilermaw_22 boilermaw_27 gravewarden_8 gravewarden_12 gravewarden_15 gravewarden_19*1.2
            MEET meet
            WARD ward
            LAUGH gravewarden_2
            CACKLE gravewarden_3
            FIREWORK victory*1.6
            CONFETTI victory
            SPARKLE victory
            """;
    private record Heard(Cue cue, float volume) {}
    /**
     * Where there is no fight, and as the dead come in, everybody is heard walking, from where it is and only close by: its volume falls with the square of the
     * distance. Above 1 it is heard that much further. {@code gap}: ticks between two steps of the same one. {@code over}: heard with it.
     */
    private record Foot(Cue cue, @Nullable Cue over, float volume, float pitch, int gap) {
        Foot(float volume, float pitch, int gap) { this(Cue.WALK, null, volume, pitch, gap); }
    }
    /** The Ticktick's feet: one, and the other softer. */
    private static final Foot TIP = new Foot(Cue.SCUTTLE, null, 1, 1, 5), TAP = new Foot(Cue.SCUTTLE, null, 0.7f, 1, 5);
    private static final Map<String, Foot> FEET = new HashMap<>();
    static {
        for (String step : List.of("tinguard_1", "tinguard_3", "tinguard_50")) FEET.put(step, new Foot(0.9f, 1, 6));
        FEET.put("ticktick_1", TIP);
        for (String step : List.of("brassclaw_1", "brassclaw_2", "brassclaw_6")) FEET.put(step, new Foot(0.9f, 0.96f, 8));
        for (String step : List.of("bombard_3", "bombard_4")) FEET.put(step, new Foot(1.1f, 0.9f, 8));
        for (String step : List.of("boilermaw_11", "boilermaw_12")) FEET.put(step, new Foot(1.33f, 0.8f, 8));
        // The dead: bones over the same thud.
        for (String step : List.of("boneguard_4", "boneguard_5", "boneguard_6", "palebow_4", "palebow_5")) FEET.put(step, new Foot(Cue.WALK, Cue.WALK_BONE, 0.8f, 1.04f, 6));
        for (String step : List.of("tollkeeper_1", "tollkeeper_3")) FEET.put(step, new Foot(Cue.WALK, Cue.WALK_BONE, 1.2f, 0.88f, 8));
        for (String step : List.of("marrowhound_0", "marrowhound_2", "marrowhound_3")) FEET.put(step, new Foot(Cue.WALK, Cue.WALK_BONE, 0.5f, 1.2f, 10));
    }
    private record Step(GenericModel who, Foot foot, Point at) {}
    /** So many ticks between two steps for one listener, whoever they are from: only somebody at half the distance is heard sooner. */
    private static final int STEPS = 6;
    /** Where there is no fight the steam comes lower and seldom, and nobody taps with a foot. */
    private static final Map<Cue, Cue> CALM = Map.of(Cue.STEAM, Cue.PUFF, Cue.STEAM_BIG, Cue.PUFF);
    /** The ground takes the dead back while the Boilermaw walks home: that is hardly heard under his steps. */
    private static final Set<Cue> BONES = Set.of(Cue.STEP_BONE, Cue.FALL_BONE, Cue.HOUND_DEATH, Cue.HOUND_HURT);
    private static final Map<String, List<Heard>> HEARD = new HashMap<>();
    static {
        for (String line : TABLE.lines().toList()) {
            String[] words = line.split(" ");
            for (int i = 1; i < words.length; i++) {
                String[] effect = words[i].split("\\*");
                HEARD.computeIfAbsent(effect[0], _ -> new ArrayList<>()).add(new Heard(Cue.valueOf(words[0]), effect.length > 1 ? Float.parseFloat(effect[1]) : 1));
            }
        }
    }
    /** One of the effects a creature's clip carries: heard when the client draws it. */
    static void clip(GenericModel model, AnimationEffect effect) {
        if (effect.effect() == null || model.getPosition().y() <= -5) return;
        effect(model.getInstance(), effect.effect(), model.getPosition().add(0, 1, 0), model, model.getVisualLagTicks());
        Sounds sounds = WORLDS.get(model.getInstance());
        if (sounds != null && BRASS.contains(model.getId())) sounds.brass.put(model, sounds.tick);
    }
    /** One of the stage's effects, as it is played. */
    static void effect(Instance world, String name, Point at) { effect(world, name, at, null, 0); }
    private static void effect(@Nullable Instance world, String name, Point at, @Nullable GenericModel who, int delay) {
        Sounds sounds = world == null ? null : WORLDS.get(world);
        if (sounds == null || sounds.phase == null) return;
        name = name.substring(name.indexOf(':') + 1);
        if (name.equals("tinguard_1") && at.distanceSquared(sounds.knight) < 4) {
            if (sounds.walked > 3) {   // not as he sets off, nor when he stands
                sounds.add(Cue.STEP_KNIGHT, at, 1, 1, delay);
                sounds.add(Cue.EARTH_KNIGHT, at, 1, 1, delay);   // the weight under it
                sounds.add(Cue.GEAR_KNIGHT, at, 1, 1, delay + 2);   // the piston that lifts his other foot
            }
            return;
        }
        if (sounds.phase.duel() && !name.startsWith("boilermaw") && !name.startsWith("gravewarden") && !OF_THE_DUEL.contains(name)) return;
        Foot foot = who == null ? null : FEET.get(name);
        if (foot != null && sounds.phase.fight && (sounds.phase != Phase.ATTACK || foot.over == null)) foot = null;
        // In the film the camera is further away from him than his steps are heard in the city.
        if (foot != null && sounds.phase != Phase.CITY && name.startsWith("boilermaw")) { sounds.add(Cue.WALK_BIG, at, 1, 0, delay); return; }
        if (foot != null) {
            Long last = sounds.stepped.get(who);
            if (last != null && sounds.tick - last < foot.gap) return;
            if (foot == TIP && !sounds.tipped.remove(who)) sounds.tipped.add(who); else if (foot == TIP) foot = TAP;
            sounds.stepped.put(who, sounds.tick);
            sounds.steps[sounds.in(delay)].add(new Step(who, foot, at.sub(0, 0.8, 0)));
            return;
        }
        List<Heard> heard = HEARD.get(name);
        if (heard != null) for (Heard one : heard) {
            Cue cue = sounds.phase.fight ? one.cue : CALM.getOrDefault(one.cue, one.cue);
            // The steam is only for the morning and the city.
            if (!sounds.phase.fight && cue == Cue.STEP_TIN || cue == Cue.PUFF && (sounds.phase == Phase.VICTORY || sounds.phase == Phase.PARTY)) continue;
            sounds.add(cue, at, sounds.phase == Phase.VICTORY && BONES.contains(cue) ? one.volume * 0.35f : one.volume, 0, delay);
        }
    }

    static void at(Instance world, Cue cue, Point at, double volume) { at(world, cue, at, volume, 0); }
    static void at(Instance world, Cue cue, Point at, double volume, int delay) {
        Sounds sounds = WORLDS.get(world);
        if (sounds != null && sounds.phase != null) sounds.add(cue, at, (float) volume, 0, delay);
    }

    /** Where the one is that the camera follows down the street: his steps are heard over everybody else's. */
    static void knight(Instance world, Point at) {
        Sounds sounds = WORLDS.get(world);
        if (sounds == null) return;
        sounds.walked = Math.hypot(at.x() - sounds.knight.x(), at.z() - sounds.knight.z()) > 0.01 ? sounds.walked + 1 : 0;
        sounds.knight = at;
    }

    /** Something heavy comes down on the floor. */
    static void slam(Instance world, boolean fire, Point at, double scale) {
        at(world, fire ? Cue.SLAM_FIRE : Cue.SLAM_SOUL, at, Math.min(1, 0.85 * scale));
        at(world, Cue.DEBRIS, at, Math.min(1.5, scale), 2);
        if (scale >= 2) at(world, Cue.COLLAPSE, at, 1);
    }
    /** A blow of one leader on the other. */
    static void blow(Instance world, boolean fist, Point at, boolean heavy) {
        at(world, fist ? Cue.FIST : Cue.SWORD, at, heavy ? 1 : 0.7);
        at(world, fist ? Cue.HURT_GRAVE : Cue.BODY, at, heavy ? 1 : 0.6);
    }
    /** The last blow. For a second after it nothing small is heard. */
    static void last(Instance world, Point at) {
        phase(world, Phase.STRUCK);
        at(world, Cue.FINAL_BLOW, at, 1);
        at(world, Cue.THUNDER, at, 0.8, 1);
        at(world, Cue.HURT_GRAVE, at, 1, 5);
        hush(world, 24);
    }
    /** The sword is driven into the ground, and the floor ripples out from it. */
    static void sword(Instance world, Point at) { at(world, Cue.SWORD_GROUND, at, 1); hush(world, 8); }
    private static void hush(Instance world, int ticks) {
        Sounds sounds = WORLDS.get(world);
        if (sounds != null) sounds.hushed = sounds.tick + ticks;
    }

    // ---------------------------------------------------------------- the phases

    /** What is heard from here on; null for nothing. Called again with the same phase it does nothing. */
    static void phase(Instance world, @Nullable Phase phase) {
        Sounds sounds = WORLDS.computeIfAbsent(world, Sounds::new);
        if (sounds.phase == phase) return;
        Phase before = sounds.phase;
        sounds.phase = phase;
        sounds.since = sounds.tick;
        sounds.listeners.values().removeIf(listener -> listener.player.getInstance() != world);
        sounds.listeners.values().forEach(listener -> { if (phase != null) begins(listener, before, phase); else ends(listener); });
        if (phase == null) { sounds.listeners.clear(); sounds.brass.clear(); sounds.stepped.clear(); sounds.tipped.clear(); for (List<One> later : sounds.due) later.clear(); for (List<Step> later : sounds.steps) later.clear(); }
    }
    /** Of a story: called as each part of it begins. */
    static void part(Instance world, Story.Part part) {
        switch (part) {
            case MORNING, WALK -> phase(world, Phase.MORNING);
            case ATTACK -> phase(world, Phase.ATTACK);
            case RUN -> phase(world, Phase.RUN);
            case ARENA -> phase(world, Phase.ARENA);
            case BATTLE -> phase(world, Phase.BATTLE);
            case VICTORY -> phase(world, Phase.LAST_STAND);
            case PARTY -> phase(world, Phase.PARTY);
            default -> phase(world, null);
        }
    }
    /**
     * With these, after a black picture, the song begins again. A client that changes to other speakers drops every sound it plays
     * and does not tell the server: whoever lost the song that way has it back here.
     */
    private static final Set<Phase> AGAIN = java.util.EnumSet.of(Phase.MORNING, Phase.ARENA, Phase.CITY);
    /** A phase begins for somebody, or they come into it ({@code before} is null). */
    private static void begins(Listener listener, @Nullable Phase before, Phase phase) {
        if (listener.player != null && (AGAIN.contains(phase) || !SINGS.containsKey(listener.player))) sing(listener.player);
    }
    /** All is over for somebody. */
    private static void ends(Listener listener) {
        for (Sound.Source source : new Sound.Source[]{HOSTILE, BLOCK, AMBIENT}) listener.player.stopSound(SoundStop.source(source));
    }

    // ---------------------------------------------------------------- who hears what

    /** At most so many sounds a tick, and so many of them out of the crowd. */
    static final int MOST = 8, SMALL = 3;
    /** Where there is no fight: ticks between two sounds of weight 1, and between one of the crowd and any small one before it. */
    private static final int OWN = 5, CROWD_REST = 8;
    private static final double FAINT = 0.03;
    /** While a chime of the panel sounds, everything but the crowd is this much softer. */
    private static final int CHIME = 30;
    private static final float ASIDE = 0.4f;
    /** To be called when a chime is sent to this player. */
    static void chime(Player player) {
        Sounds sounds = WORLDS.get(player.getInstance());
        Listener listener = sounds == null ? null : sounds.listeners.get(player);
        if (listener != null) listener.chime = sounds.tick + CHIME;
    }

    private record One(Cue cue, Point at, float volume, float pitch) {}
    private static final class Listener {
        final Player player;
        /** The tick each cue was last sent to them, and the tick a chime is over. */
        final long[] last = new long[Cue.ALL.length];
        long chime;
        /** The tick of the last sound of weight 1, and of the last one of weight 0 or 1. */
        long own = -1000, small = -1000;
        /** The tick of the last step, and how far away it was. */
        long stepped = -1000;
        double step;
        Listener(Player player) { this.player = player; Arrays.fill(last, -1000); }
    }

    private static final Map<Instance, Sounds> WORLDS = new IdentityHashMap<>();
    private static final SplittableRandom RANDOM = new SplittableRandom();
    static { MinecraftServer.getSchedulerManager().scheduleTask(() -> { song(); WORLDS.values().forEach(Sounds::send); }, TaskSchedule.immediate(), TaskSchedule.tick(1), ExecutionType.TICK_END); }

    private final Instance world;
    private final Map<Player, Listener> listeners = new IdentityHashMap<>();
    private @Nullable Phase phase;
    /** The film's camera while it is on: the client hears from where it looks. */
    private @Nullable Entity camera;
    private long tick, since, hushed;
    private Point knight = new Vec(0, -1000, 0);
    /** For so many ticks he has been walking. */
    private int walked;
    /** What is heard in the next ticks, by the tick. */
    @SuppressWarnings("unchecked") private final List<One>[] due = new List[16];
    @SuppressWarnings("unchecked") private final List<Step>[] steps = new List[16];
    /** When each of them last put a foot down. */
    private final Map<GenericModel, Long> stepped = new IdentityHashMap<>();
    /** Whose next step is the soft one. */
    private final Set<GenericModel> tipped = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    /** This tick's best of each cue for the listener at hand, and how much it matters. */
    private final One[] best = new One[Cue.ALL.length];
    private final double[] score = new double[Cue.ALL.length];

    private Sounds(Instance world) { this.world = world; for (int i = 0; i < due.length; i++) { due[i] = new ArrayList<>(); steps[i] = new ArrayList<>(); } }

    /** The film is on, seen through this camera; null: they walk about. */
    static void camera(Instance world, @Nullable Entity camera) { WORLDS.computeIfAbsent(world, Sounds::new).camera = camera; }

    private void add(Cue cue, Point at, float volume, float pitch, int delay) {
        due[in(delay)].add(new One(cue, at, volume, pitch));
    }
    private int in(int delay) { return (int) ((tick + Math.min(delay, due.length - 1)) % due.length); }

    private void walk(Listener listener, Point ears, List<Step> now) {
        now.sort(java.util.Comparator.comparingDouble(step -> step.at.distanceSquared(ears) / Math.pow(Math.max(1, step.foot.volume), 2)));
        Step step = now.getFirst();
        double away = step.at.distance(ears);
        if (tick - listener.stepped < STEPS && away > listener.step / 2) return;
        double near = 1 - step.at.distance(ears) / (step.foot.cue.far * Math.max(1, step.foot.volume));   // the client takes this off once more
        if (near <= 0.05) return;
        listener.stepped = tick; listener.step = away;
        // More than 1 only carries further: that must not shrink with the distance.
        float volume = step.foot.volume > 1 ? step.foot.volume : (float) (step.foot.volume * near), pitch = step.foot.pitch;
        // A machine puts its foot down the same way every time: one recording and one pitch for each of them. The dead do not.
        boolean brass = step.foot.over == null;
        long own = brass ? java.util.UUID.nameUUIDFromBytes(String.valueOf(System.identityHashCode(step.who)).getBytes()).getMostSignificantBits() : RANDOM.nextLong();
        pitch *= (float) (1 + (brass ? new java.util.Random(own).nextDouble(-0.05, 0.05) : RANDOM.nextDouble(-0.05, 0.05)));
        play(listener.player, step.foot.cue, step.at, volume, pitch, own);
        if (step.foot.over != null) play(listener.player, step.foot.over, step.at, volume, pitch, own);
    }

    private void send() {
        List<One> now = due[(int) (tick % due.length)];
        List<Step> feet = steps[(int) (tick % steps.length)];
        if (phase != null) {
            if (phase == Phase.VICTORY || phase == Phase.PARTY) celebrate((int) (tick - since));
            if (!listeners.isEmpty()) listeners.values().removeIf(listener -> listener.player.getInstance() != world);
            for (Player player : world.getPlayers()) {
                Listener listener = listeners.get(player);
                if (listener == null) { listeners.put(player, listener = new Listener(player)); begins(listener, null, phase); }
                if (!now.isEmpty()) choose(listener, ears(player), now);
                if (!feet.isEmpty()) walk(listener, ears(player), feet);
            }
        }
        now.clear();
        feet.clear();
        tick++;
    }
    /** Those who watch a film of their own, and its camera. */
    private static final Map<Player, Entity> THROUGH = new ConcurrentHashMap<>();
    static void through(Player player, @Nullable Entity camera) { if (camera == null) THROUGH.remove(player); else THROUGH.put(player, camera); }

    private Point ears(Player player) {
        Entity own = THROUGH.get(player);
        if (own != null) return own.getPosition();
        return camera != null ? camera.getPosition() : player.getPosition().add(0, Stage.EYES, 0);
    }

    /** The loudest of each cue, then the most important of those. */
    private void choose(Listener listener, Point ears, List<One> now) {
        Arrays.fill(best, null);
        for (int i = 0; i < now.size(); i++) {
            One one = now.get(i);
            Cue cue = one.cue;
            int number = cue.ordinal();
            if (tick - listener.last[number] < cue.gap || cue.weight < 2 && tick < hushed) continue;
            if (!phase.fight && (cue.weight == 0 && tick - listener.small < CROWD_REST || cue.weight == 1 && tick - listener.own < OWN)) continue;
            double x = one.at.x() - ears.x(), y = one.at.y() - ears.y(), z = one.at.z() - ears.z(), away = Math.sqrt(x * x + y * y + z * z);
            double loud = one.volume * (1 - away / cue.far);
            if (loud < FAINT || best[number] != null && score[number] >= cue.weight + loud) continue;
            best[number] = one;
            score[number] = cue.weight + loud;
        }
        for (int sent = 0, small = 0; sent < MOST; ) {
            int first = -1;
            for (int i = 0; i < best.length; i++) if (best[i] != null && (first < 0 || score[i] > score[first])) first = i;
            if (first < 0) return;
            One one = best[first];
            best[first] = null;
            if (one.cue.weight == 0 && small++ >= (phase.fight ? SMALL : 1)) return;   // only the crowd is left
            sent++;
            listener.last[first] = one.cue.weight == 0 ? tick + RANDOM.nextInt(one.cue.gap + 1) : tick;
            if (one.cue.weight < 2) listener.small = tick;
            if (one.cue.weight == 1) listener.own = tick;
            double spread = one.cue.weight < 2 ? 0.08 : 0.03;
            float volume = one.volume * (one.cue.weight > 0 && tick < listener.chime ? ASIDE : 1);
            play(listener.player, one.cue, one.at, volume, one.pitch != 0 ? one.pitch : (float) (1 + RANDOM.nextDouble(-spread, spread)));
        }
    }

    // ---------------------------------------------------------------- the song

    /** The event of the song, one of the client's own files: its name and volume are in sounds.json. How long that file lasts, in ticks; its end fades out. */
    private static final SoundEvent SONG = SoundEvent.of(Key.key("wsee", "music"), null);
    private static final int LASTS = 4275;
    /** The tick from which each player hears it, whatever world they are in. */
    private static final Map<Player, Long> SINGS = new ConcurrentHashMap<>();
    private static long clock;
    /**
     * It begins with the first picture of a story, or with the city for somebody who has not seen one, and goes on through all that follows, from its beginning again when it is over.
     * The client places sounds of one channel only, so this one is heard everywhere. It is on the source MUSIC: the slider for music goes for it. Of its own the client plays none here,
     * as neither the dimension nor its biomes name any.
     */
    private static void song() {
        clock++;
        SINGS.keySet().removeIf(player -> !player.isOnline());
        SINGS.forEach((player, since) -> { if (clock - since >= LASTS) sing(player); });
    }
    /** From the beginning, and never twice at a time. */
    private static void sing(Player player) {
        SINGS.put(player, clock);
        player.stopSound(SoundStop.named(SONG.key()));
        player.sendPacket(new SoundEffectPacket(SONG, MUSIC, player.getPosition(), 1, 1, 0));
    }
    /** The client has loaded its packs anew, and with that dropped all sounds. */
    static void loaded(Player player) { if (SINGS.containsKey(player)) sing(player); }

    // ---------------------------------------------------------------- the celebration

    /** Ticks after the pit has closed until the joy is at its height. */
    private static final double GROWS = 190;
    /** How far away the camera's neighbours are heard to clap. */
    private static final double CROWD = 34;

    /** {@code beat}: ticks since the pit closed, or since the street began to celebrate. */
    private void celebrate(int beat) {
        boolean street = phase == Phase.PARTY;
        float joy = street ? 1 : (float) Math.min(1, 0.45 + 0.55 * beat / GROWS);
        if (street ? beat % 26 == 13 : beat % 34 == 24) crowd(Cue.APPLAUSE, joy, 0);
    }
    /** The kinds that clap. */
    private static final List<String> BRASS = List.of("ticktick.bbmodel", "tinguard.bbmodel", "hootvalve.bbmodel", "brassclaw.bbmodel", "bombard.bbmodel", "boilermaw.bbmodel");
    /** The tick at which each of them last did something in its clip, and for how long after it counts as one that can clap. */
    private final Map<GenericModel, Long> brass = new IdentityHashMap<>();
    private static final int LIVELY = 80;
    /** From one of the brass creatures around whoever watches. */
    private void crowd(Cue cue, float volume, int delay) {
        brass.values().removeIf(last -> tick - last > LIVELY);
        for (Player player : world.getPlayers()) {
            Point ears = ears(player);
            GenericModel who = null;
            double best = -1;
            for (GenericModel model : brass.keySet()) {
                Point at = model.getPosition();
                if (at.y() < -5 || at.distanceSquared(ears) > CROWD * CROWD) continue;
                double wish = RANDOM.nextDouble();
                if (wish > best) { best = wish; who = model; }
            }
            if (who != null) { add(cue, who.getPosition().add(0, 1.5, 0), volume, 0, delay); return; }
        }
    }

    private static void play(Player player, Cue cue, Point at, float volume, float pitch) { play(player, cue, at, volume, pitch, RANDOM.nextLong()); }
    /** {@code seed}: which of the event's recordings the client takes. */
    private static void play(Player player, Cue cue, Point at, float volume, float pitch, long seed) {
        player.sendPacket(new SoundEffectPacket(cue.event, cue.source, at, volume, pitch, seed));
    }
}
