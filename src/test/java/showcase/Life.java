package showcase;

import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.Entity;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.metadata.display.AbstractDisplayMeta;
import net.minestom.server.entity.metadata.display.ItemDisplayMeta;
import net.minestom.server.instance.Instance;
import net.minestom.server.instance.block.Block;
import net.minestom.server.item.ItemStack;
import net.minestom.server.item.Material;
import net.minestom.server.network.packet.server.play.ParticlePacket;
import net.minestom.server.particle.Particle;
import net.minestom.server.timer.TaskSchedule;
import showcase.Anecdotes.Tale;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;

/**
 * A day in the gear city, for whoever walks through it between two shows: little stories and the neighbours around
 * them, all at once and over and over. Everybody in a scene goes home when it is over, the way they came, so that it can
 * begin again without anything jumping. The creatures are the film's own, borrowed while it is not on: see
 * {@link Stage#borrow}. All places here are places in the world, feet on the ground: the street is at y 5.
 */
final class Life {
    /** A scene begins this long before its tick 0, with everybody already busy. */
    static final int LEAD = 60;
    /** So long a film goes on after the last beat; and so long after its beginning somebody else may still join it. */
    private static final int AFTER = 24, JOIN = 24;
    /** The pace at which each creature's feet do not slide. */
    private static final double WALK = 0.052, SCURRY = 0.2, CRAB = 0.072, LUMBER = 0.038, TOLL = 0.046, LOPE = 0.29;

    /** How many of each model it needs, for the pack builder. */
    static int count(String model) {
        return switch (model) {
            case "tinguard.bbmodel" -> 64; case "ticktick.bbmodel" -> 31; case "brassclaw.bbmodel" -> 8;
            case "boneguard.bbmodel" -> 5; case "hootvalve.bbmodel" -> 3;
            case "boilermaw.bbmodel", "bombard.bbmodel", "marrowhound.bbmodel", "tollkeeper.bbmodel", "shroud.bbmodel" -> 1;
            default -> 0;
        };
    }

    private final Stage stage;
    private final Instance instance;
    private final List<Scene> scenes = new ArrayList<>();
    private final Map<String, Integer> cast = new HashMap<>();
    /** Those of the scenes that players collect. */
    private final List<Anecdotes.Scene> tales = new ArrayList<>();
    List<Anecdotes.Scene> tales() { return tales; }
    private final Map<Tale, Scene> told = new EnumMap<>(Tale.class);

    Life(Stage stage, Instance instance) {
        this.stage = stage; this.instance = instance;
        smith(); stall(); carter(); neighbour(); organ(); lamplighter();
        potato(); water(); glass(); skittles(); fetch(); toll(); ghost(); sweeper(); race();
        neighbours(); strollers(); square();
        guards();   // after the square, whose walks would all change if they had to go round it
        scenes.forEach(Scene::close);
        hide();
    }

    // ---------------------------------------------------------------- the stories

    /** A smith at his anvil, and a helper who would rather sleep. */
    private void smith() {
        Scene s = new Scene("The smith and his helper", 256);
        Folk helper = s.cast("ticktick", 51.5, 31.8, 140).loop("sleep");
        Folk smith = s.cast("tinguard", 51.06, 34.1, 124).loop("tinker");
        s.tells(Tale.SMITH, smith);
        s.take = new Takes()
                .at(-60, 49.8, 6.8, 29.5, 52.4, 5.1, 34.9).at(-6, 49.8, 6.8, 29.5, 52.4, 5.1, 34.9).at(48, 49.8, 6.8, 29.4, 52.4, 5.1, 34.8)
                .at(102, 49.7, 6.8, 29.3, 52.3, 5.2, 34.8).at(156, 49.4, 6.8, 29.7, 51.0, 5.3, 35.5).at(210, 49.4, 6.8, 29.9, 50.9, 5.3, 35.7)
                .at(270, 49.7, 6.8, 29.5, 52.4, 5.1, 34.9);
        // He hears it snore, goes over, and brings the hammer down next to it.
        smith.until(46).loop("idle").rest(8).face(51.4, 31.6).rest(16).go(51.15, 33.2, WALK, "walk").loop("idle").face(51.4, 31.6).until(88).once("ready", 30);
        s.seen(110, () -> StageEffects.at(instance, StageEffects.DUST_RING, new Vec(51.2, 5.1, 32.7), 0.7));
        s.seen(110, () -> Sounds.at(instance, Sounds.Cue.HAMMER, new Vec(51.2, 5.1, 32.7), 2.5));
        smith.rest(24).go(51.06, 34.1, WALK, "walk").loop("idle").turn(124).rest(8).loop("tinker").stay();
        // Wide awake at once, and very busy. For as long as he is looking.
        helper.until(98).loop("idle").once("alarm", 34).go(50.2, 32.6, SCURRY, "walk").go(49.7, 34.7, SCURRY, "walk").face(51, 34).loop("beg").until(212);
        s.ends(helper.tick + 34);   // he does not look any more, and it sleeps again
    }

    /** A Ticktick begs at the fruit stall until the keeper gives in. He should not have. */
    private void stall() {
        Scene s = new Scene("The fruit stall", 300);
        Folk keeper = s.cast("brassclaw", 111.9, 2.7, -8).loop("life");
        s.tells(Tale.STALL, keeper);
        s.take = new Takes()
                .at(-60, 117.2, 6.9, 7.5, 112.6, 6.1, 3.7).at(-6, 117.2, 6.9, 7.5, 112.1, 6.1, 4.4).at(48, 117.2, 6.9, 7.5, 112.0, 6.1, 4.7)
                .at(102, 117.2, 6.9, 7.5, 112.1, 5.8, 4.5).at(156, 117.2, 6.9, 7.5, 112.6, 5.1, 3.7).at(210, 117.2, 6.9, 7.5, 112.9, 4.9, 3.3)
                .at(294, 117.2, 6.9, 7.5, 112.9, 4.9, 3.3);
        Folk beggar = s.cast("ticktick", 105.6, 5.9, 0);
        beggar.until(-30).go(109.4, 5.4, SCURRY, "walk").face(112.3, 2.9).loop("beg");
        // He looks the other way. So it goes round to the other way.
        keeper.until(74).turn(-52);
        beggar.until(98).go(111.4, 7.6, SCURRY, "walk").go(115.4, 5.6, SCURRY, "walk").face(112.3, 2.9).loop("beg");
        keeper.until(176).turn(-46).loop("idle");
        s.when(186, () -> toss(Material.GOLDEN_APPLE, new Vec(113.4, 6.9, 4.4), new Vec(115, 6.2, 5.3), 12, 1.1));
        s.seen(200, () -> Sounds.at(instance, Sounds.Cue.MUNCH, new Vec(115, 6.2, 5.3), 1));
        beggar.until(198).loop("cheer").until(360);
        // Word gets round.
        double[][] more = {{102, 5.6, 109.7, 5.2, 184}, {101, 7.8, 110.6, 7.2, 186}, {100.4, 6.4, 112.7, 7.9, 190}};
        for (double[] m : more) s.cast("ticktick", m[0], m[1], -90).rest((int) m[4] % 7 * 8).loop("life").until((int) m[4]).go(m[2], m[3], SCURRY, "walk").face(112.3, 2.7).loop("beg").until((int) m[4] + 130);
        keeper.until(230).turn(8).once("alarm", 40);
        s.ends(keeper.tick);
        s.talkers(104.6, 1.6, 0);
        s.passer(96, 6, 88, 0.5);
        s.cast("ticktick", 97.5, 7.5, 180).loop("sleep");
    }

    /** A carter whose hat slides over his eyes on the long bridge. */
    private void carter() {
        Scene s = new Scene("The carter's hat", 270);
        Folk carter = s.cast("tinguard", 139.3, 13.84, 0);
        s.tells(Tale.CARTER, carter);
        s.take = new Takes()
                .at(-60, 144.7, 10.8, 11.9, 139.1, 7.9, 14.1).at(0, 146.8, 10.8, 13.1, 141.4, 8.2, 15.6).at(60, 148.9, 10.8, 14.2, 143.7, 8.5, 17.3)
                .at(120, 149.8, 10.8, 14.6, 144.7, 8.6, 17.7).at(180, 150.8, 10.8, 14.2, 146.0, 8.3, 17.8).at(240, 152.5, 10.8, 13.5, 147.4, 8.5, 16.7)
                .at(300, 154.6, 10.8, 12.9, 149.2, 8.7, 15.5).at(380, 156.6, 10.8, 13.3, 151.8, 8.6, 16.9);
        carter.cart = stage.borrow("handcart.bbmodel", "idle", 0, -31, 0, 0, 1);
        // The hat is over his eyes when he finds the lamp; he begs its pardon.
        carter.go(145.4, 17.1, WALK, "carry").loop("idle").face(146.5, 18.5).once("hit", 24).once("look", 52).once("greet", 36);
        carter.go(147.2, 16.1, WALK, "carry").go(154, 15.7, WALK, "carry").loop("idle");
        s.ends(carter.tick);
        carter.rest(60);
        // The owl on that lamp has had enough of it, flies a round over the roofs, and comes back.
        Folk owl = s.cast("hootvalve", 0.95f, 146.5, 18.5, -120).loop("life");
        owl.level = 13.3;
        owl.until(74).loop("walk").once("takeoff", 24);
        owl.fly(98, 520, new Vec(146.5, 13.3, 18.5), new Vec(143, 16, 21), new Vec(134, 17.5, 20), new Vec(124, 21, 12), new Vec(114, 25, 8),
                new Vec(108, 26, 22), new Vec(118, 23, 36), new Vec(134, 19, 34), new Vec(144, 16, 26), new Vec(146.5, 13.3, 18.5));
        owl.until(520).loop("life").turn(-120);
        // The next one in his way has eyes of its own.
        s.cast("ticktick", 154.6, 17.0, 60).until(146).go(149.4, 16.3, SCURRY, "walk").turn(60).loop("life").until(218).loop("idle").face(147, 16.3).once("alarm", 30).go(151.0, 13.4, SCURRY, "walk").face(149, 16).loop("idle").rest(80);
        s.talkers(134, 8.4, 0);
        s.passer(131, 10.5, 118, 9);
        s.passer(118, 13, 131, 14.6);
    }

    /** A Boilermaw in his doorway, and somebody very small who has never seen one. */
    private void neighbour() {
        Scene s = new Scene("The big neighbour", 272);
        Folk big = s.cast("boilermaw", 105.0, 23.1, -135).loop("keeper");   // no further back: his head would be in the lintel
        s.tells(Tale.NEIGHBOUR, big);
        s.take = new Takes()
                .at(-60, 109.5, 0.2, 21.5, 103.7, 1.1, 22.9).at(-6, 109.5, 0.2, 21.5, 103.5, 1.1, 21.9).at(48, 109.5, 0.2, 21.5, 103.5, 1.1, 21.7)
                .at(102, 109.5, 0.2, 21.5, 103.5, 1.1, 21.5).at(156, 109.5, 0.2, 21.5, 103.5, 0.9, 21.1).at(210, 109.5, 0.2, 21.5, 103.5, 0.8, 21.0)
                .at(292, 109.5, 0.2, 21.5, 103.5, 0.8, 21.0);
        Folk mother = s.cast("tinguard", 97.0, 17.4, 0);
        mother.go(102.6, 19.9, WALK, "walk").loop("idle").face(105.3, 24.4).once("greet", 34).go(105.7, 19.3, WALK, "walk").loop("idle").rest(8).face(106.2, 20.6).rest(14).loop("chat").until(480);
        // Three small ones behind, in hops.
        Folk last = null;
        for (int i = 0; i < 3; i++) {
            Folk one = s.cast("ticktick", 95.6 - i * 1.5, 16.8 - i * 0.6, 0);
            one.rest(40 + i * 5).go(98.2 - i * 1.4, 18.0 - i * 0.6, SCURRY, "walk").loop("idle").rest(50 + i * 3).go(101.0 - i * 1.5, 19.2 - i * 0.7, SCURRY, "walk").loop("idle").face(105.3, 24.4);
            if (i < 2) one.until(140 + i * 13).go(103.8 - i * 1.6, 19.8, SCURRY, "walk").loop("idle").rest(34).go(i == 0 ? 104.6 : 103.0, i == 0 ? 20.4 : 19.8, SCURRY, "walk").face(106.2, 20.6).loop(i == 0 ? "idle" : "life").until(330 + (1 - i) * 24);
            last = one;
        }
        // The last one has never seen anybody so big. The others wait for it.
        last.until(84).go(106.2, 20.7, SCURRY, "walk").face(105.3, 24.4).loop("beg").until(160).loop("cheer").until(222).loop("idle").face(105.7, 19.4).once("alarm", 32).go(106.6, 19.9, SCURRY, "walk").loop("idle");
        s.ends(last.tick + 10);
        last.until(378);
        big.until(126).loop("cheer").until(206).loop("keeper");
    }

    /** The barrel organ, which nobody has time for, until one stays. */
    private void organ() {
        Scene s = new Scene("The barrel organ", 420);
        s.cast("musicbox", 1.1f, -33, -6, -82).loop("play");
        Folk player = s.cast("tinguard", -32.5, -8.3, -70).loop("chat");
        s.tells(Tale.ORGAN, player);
        s.take = new Takes()
                .at(-60, -29.3, 2.2, -12.8, -32.5, 1.9, -7.7).at(0, -29.3, 2.2, -12.8, -32.5, 1.9, -7.7).at(60, -29.3, 2.2, -12.8, -31.6, 1.9, -7.2)
                .at(120, -29.3, 2.2, -12.8, -30.8, 1.9, -6.9).at(180, -29.3, 2.2, -12.8, -31.1, 1.9, -7.1).at(240, -29.3, 2.2, -12.8, -31.2, 1.9, -7.1)
                .at(300, -29.3, 2.2, -12.8, -31.2, 1.9, -7.1);
        // Good day! But nobody has the time.
        Folk busy = s.cast("tinguard", -34.0, -0.6, 0);
        busy.go(-28.0, -3.4, WALK, "walk").go(-14, -1.5, WALK, "walk").loop("idle").until(540);
        player.until(30).face(-29, -3.5).loop("idle").once("greet", 34).turn(-70).rest(24).loop("chat");
        // Then somebody stays.
        Folk first = s.cast("ticktick", -20, 3, 0);
        first.until(56).go(-26.4, -2.4, SCURRY, "walk").loop("idle").rest(14).go(-29.4, -4.8, SCURRY, "walk").face(-33, -6).loop("idle").rest(16).loop("cheer").until(400);
        Folk second = s.cast("tinguard", -20, 1.6, 0);
        second.go(-26.2, -0.6, WALK, "walk").loop("idle").face(-33, -6).rest(14).go(-30.2, -2.2, WALK, "walk").face(-33, -6).loop("cheer").until(420);
        s.cast("brassclaw", -40, 4.6, 0).until(40).go(-33.8, -0.7, CRAB, "walk").face(-32.6, -6).loop("cheer").until(430);
        s.cast("ticktick", -20, 5, 0).until(150).go(-28.4, -2.6, SCURRY, "walk").face(-33, -6).loop("cheer").until(380);
        player.until(212).loop("idle").once("greet", 34).loop("cheer");
        s.ends(player.tick + 30);
        player.until(420);
        s.talkers(-41, 9, 0);
        s.passer(-44, 12, -30, 17);
    }

    /** The lamplighter, and the owl that was asleep on his lamp. */
    private void lamplighter() {
        Scene s = new Scene("The lamplighter", 284);
        Stage.Actor here = lamp(77.5, -7.5), there = lamp(85.5, -7.5);
        s.when(-LEAD, () -> { light(here, "off"); light(there, "off"); });
        Folk man = s.cast("tinguard", 73.6, -4.9, 0);
        s.tells(Tale.LAMPLIGHTER, man);
        s.take = new Takes()
                .at(-60, 80.5, 8.6, 0.3, 76.9, 7.9, -4.5).at(0, 81.7, 8.6, 0.1, 78.0, 7.8, -4.7).at(60, 83.0, 8.6, 0.2, 79.1, 7.9, -4.4)
                .at(120, 85.9, 8.6, 0.3, 82.9, 8.1, -4.9).at(180, 88.7, 8.6, 0.0, 86.4, 7.9, -5.5).at(240, 89.5, 8.6, -0.0, 86.9, 7.9, -5.4)
                .at(307, 89.1, 8.6, -0.0, 86.4, 7.9, -5.4);
        man.go(77.2, -5.4, WALK, "walk").loop("idle").face(77.6, -7.5).until(20).once("ready", 30);
        s.when(41, () -> { light(here, "idle"); here.animations().playOnce("light", 0, null); });
        // Somebody was asleep up there, and looks for a quieter one.
        Folk owl = s.cast("hootvalve", 1.0f, 77.5, -7.1, 0).loop("life");
        owl.level = 9;   // on the awning right above the lamp
        owl.until(43).loop("walk").once("takeoff", 24);
        owl.fly(50, 150, new Vec(77.5, 9, -7.1), new Vec(78.6, 9.5, -5.6), new Vec(81.4, 9.3, -5.6), new Vec(86.6, 9.6, -5.8), new Vec(88.5, 9, -7.1));
        owl.until(150).loop("life").turn(0);
        man.face(80, -3).rest(14).go(84.0, -5.5, WALK, "walk").loop("idle").face(85.5, -7.5).rest(2).once("look", 50).once("greet", 36);
        s.ends(man.tick);
        // Not here either, then: back to the first one, once he is out of the way.
        owl.until(470).loop("walk").once("takeoff", 24);
        owl.fly(477, 580, new Vec(88.5, 9, -7.1), new Vec(86.6, 9.8, -5.6), new Vec(81.4, 10, -5.4), new Vec(78.6, 9.9, -5.8), new Vec(77.5, 9, -7.1));
        owl.until(580).loop("life").turn(0);
        s.talkers(70, 3, -90);
        s.passer(60, 0.4, 73, 0.2);
        s.when(500, () -> { light(there, "idle"); there.animations().playOnce("light", 0, null); });
    }

    /** An owl drops its baked potato between a Ticktick and a Brassclaw on the garden terrace. It is hot. */
    private void potato() {
        Scene s = new Scene("The hot potato", 380);
        Vec west = new Vec(109.5, 16.5, -17.5), east = new Vec(115.5, 16.5, -17.5);
        Folk left = s.cast("ticktick", 1.1f, 110.75, -20.5, -90).loop("life"), right = s.cast("brassclaw", 0.7f, 114.1, -20.5, 90).loop("nibble");
        s.tells(Tale.POTATO, right);
        s.take = new Takes()
                .at(-60, 112.0, 17.5, -14.1, 112.5, 16.6, -19.0).at(60, 112.0, 17.5, -14.1, 112.3, 16.7, -19.0).at(150, 112.0, 17.4, -14.2, 112.2, 16.4, -19.0)
                .at(280, 112.0, 17.4, -14.2, 112.1, 16.5, -19.0).at(420, 112.0, 17.5, -14.1, 112.4, 16.6, -19.0);
        Folk owl = s.cast("hootvalve", 0.9f, east.x(), east.z(), 60).loop("life");
        owl.level = east.y();
        Thing potato = s.thing(Material.BAKED_POTATO, 0.7).steaming();
        // Over the terrace it is too hot for the owl.
        owl.until(0).loop("walk").once("takeoff", 24);
        Flight over = new Flight(6, 66, new Vec[]{east, new Vec(114.2, 17.6, -18.9), new Vec(112.1, 17.9, -19.4), new Vec(110.6, 17.5, -18.5), west});
        owl.fly(over.from, over.to, over.route);
        int drops = 36;
        // In its claws, which are higher when it flies.
        potato.held(-LEAD, over.from + 6, owl, 0.35, -0.1).held(over.from + 6, drops, owl, 0.2, 0.7);
        owl.until(66).loop("idle").turn(-150);
        Vec atLeft = new Vec(111.6, 16.2, -20.45), atRight = new Vec(113.1, 16.2, -20.45);
        int now = drops + 14;
        potato.flies(drops, now, over.along(0.425).add(0, 0.7, 0), atRight, 0);
        left.until(drops + 4).loop("idle"); right.until(drops + 4).loop("idle");
        // From one to the other, faster and faster.
        int[] holds = {14, 13, 12, 10, 9, 8, 7, 6, 5, 4, 4};
        for (int i = 0; i < holds.length; i++) {
            boolean here = i % 2 == 0;
            Folk one = here ? right : left;
            Vec from = here ? atRight : atLeft, to = here ? atLeft : atRight;
            int thrown = now + holds[i], lands = thrown + Math.max(8, 13 - i / 2);
            if (i < 6) one.until(now).once(i < 2 ? "alarm" : "hit", 1);
            else if (i < 8) one.until(now).loop("cheer");   // both of them hop now
            potato.lies(now, thrown, from).flies(thrown, lands, from, to, 1.5);
            s.seen(thrown, () -> Sounds.at(instance, Sounds.Cue.SWING, from, 0.5));
            now = lands;
        }
        owl.until(100).loop("cheer").until(now - 4).loop("idle");
        // As far away as possible: up to the one who brought it.
        int up = now + 5, caught = up + 16;
        potato.lies(now, up, atLeft).flies(up, caught, atLeft, west.add(0.1, 0.5, -0.4), 1.6);
        s.seen(up, () -> Sounds.at(instance, Sounds.Cue.SWING, atLeft, 1));
        right.until(up + 4).loop("idle").face(west.x(), west.z()); left.until(up + 4).loop("idle").face(west.x(), west.z());
        owl.until(caught).once("alarm", 22).loop("walk").once("takeoff", 24);
        owl.fly(caught + 28, caught + 92, west, new Vec(110.6, 17.6, -18.4), new Vec(112.6, 18.0, -19.0), new Vec(114.4, 17.6, -18.5), east);
        potato.held(caught, caught + 34, owl, 0.35, -0.1).held(caught + 34, caught + 88, owl, 0.2, 0.7).held(caught + 88, 9999, owl, 0.35, -0.1);
        owl.until(caught + 92).loop("life").turn(60);
        left.until(caught + 34).loop("cheer").until(caught + 100); right.until(caught + 30).loop("cheer").until(caught + 100);
        s.ends(caught + 92);
    }

    /** A Bombard that is afraid of water, and a small friend who is on the other side of it. */
    private void water() {
        Scene s = new Scene("The Bombard and the water", 520);
        double trot = SCURRY * 0.75 / 1.25;
        Folk big = s.cast("bombard", 128.5, 26.7, 0);
        s.tells(Tale.WATER, big);
        s.take = new Takes()
                .at(-60, 129.5, 10, 34.6, 129.2, 5.8, 29.8).at(534, 129.5, 10, 34.6, 129.2, 5.6, 29.8);   // above the railings, which hide the small one from the side
        Folk small = s.cast("ticktick", 0.75f, 126.5, 23.7, 0);   // it fits between the walls of the landing stage
        small.until(-24).go(126.5, 28.6, trot, "walk").go(129.5, 30, trot, "walk").go(129.5, 32.3, trot, "walk").face(129.5, 28).loop("beg").until(257);
        // As far as the edge, and no further.
        big.until(30).go(129.5, 28.8, LUMBER, "walk").loop("idle").rest(6).once("alarm", 42).go(128.5, 26.7, LUMBER, "walk").loop("life").until(292);
        // So it is fetched. From behind.
        small.go(129.5, 30, trot, "walk").go(129.0, 29.2, trot, "walk").face(128.5, 26.7).once("attack", 31).go(129.4, 29.9, trot, "walk").face(131, 27.5).loop("idle");
        big.loop("idle").once("hit", 20).turn(-50).rest(22).once("attack", 50);
        // The shot goes out over the lake, and something comes back.
        Vec dish = new Vec(127.2, 5.4, 28.9);
        s.seen(358, () -> StageEffects.bolt(instance, new Vec(129.8, 6.85, 27.8), new Vec(162, 3.5, 54), true));
        s.seen(392, () -> StageEffects.at(instance, "vent", new Vec(134.6, -1.8, 31.4), 2.2));
        s.seen(392, () -> Sounds.at(instance, Sounds.Cue.SPLASH, new Vec(134.6, -1.8, 31.4), 1));
        s.thing(Material.COD, 0.8).flies(394, 418, new Vec(134.6, -1.6, 31.4), dish, 5.5).lies(418, 470, dish);
        for (int i : new int[]{418, 429, 437, 451}) s.seen(i, () -> Sounds.at(instance, Sounds.Cue.FLOP, dish, i == 418 ? 1.4 : 0.8));
        s.seen(470, () -> Sounds.at(instance, Sounds.Cue.MUNCH, dish, 1));
        small.until(396).face(dish.x(), dish.z()).until(424).loop("cheer").until(452).go(128.4, 29.5, trot, "walk").face(dish.x(), dish.z()).loop("beg").until(478).loop("cheer").until(540);
        big.until(396).turn(25).loop("idle").until(428).loop("cheer").until(536);
        s.ends(510);   // the fish has been eaten, and both are happy
    }

    /** Two who carry a pane of glass across the square in the north-east, past everything that could break it. */
    private void glass() {
        Scene s = new Scene("The pane of glass", 480);
        double z = -61.5;
        Folk front = s.cast("tinguard", 57, z, -90), rear = s.cast("tinguard", 54, z, -90), wild = s.cast("ticktick", 62.8, -66.6, 0);
        s.tells(Tale.GLASS, front, rear);
        s.take = new Takes()
                .at(-60, 64.1, 6.9, -56.4, 60.6, 6.2, -61.3).at(0, 64.7, 6.9, -56.3, 61.2, 6.2, -61.1).at(60, 65.7, 6.9, -55.5, 62.1, 5.8, -60.3)
                .at(120, 66.9, 6.9, -55.1, 63.6, 5.3, -60.1).at(180, 67.8, 6.9, -55.8, 64.9, 5.8, -61.0).at(240, 68.6, 6.9, -56.3, 65.7, 5.9, -61.6)
                .at(300, 69.1, 6.9, -56.4, 66.2, 5.8, -61.6).at(360, 69.1, 6.9, -56.3, 66.3, 5.8, -61.6).at(420, 69.1, 6.9, -56.1, 66.3, 5.9, -61.3)
                .at(508, 68.6, 6.9, -56.2, 65.5, 5.9, -61.4);
        for (Folk one : List.of(front, rear)) one.until(-24).go(one.x + 4, z, WALK, "carry").loop("idle").rest(2).once("alarm", 38);
        wild.until(34).go(62.8, -57.8, SCURRY, "walk").go(66.3, -57.8, SCURRY, "walk").turn(180).loop("life");
        for (Folk one : List.of(front, rear)) one.go(one.x + 3.5, z, WALK, "carry").loop("idle").rest(2).once("alarm", 38);
        wild.until(142).go(66.3, -66.6, SCURRY, "walk").turn(0).loop("life");
        for (Folk one : List.of(front, rear)) one.go(one.x + 3, z, WALK, "carry").loop("idle").rest(12);
        int there = front.tick;
        // It is there, and in one piece.
        front.turn(90).rest(14).once("greet", 34).loop("cheer").until(there + 82);
        rear.rest(14).once("greet", 34).loop("cheer").until(there + 82);
        int down = there + 78;
        Vec foot = new Vec(66, 5.02, z);
        s.thing(Material.GLASS_PANE, 2.1).standing()
                .during(-LEAD, there, _ -> front.seen(0, 0).add(rear.seen(0, 0)).mul(0.5).add(0, 0.35, 0))
                .during(there, there + 6, now -> foot.add(0, 0.35 * (there + 6 - now) / 6, 0).asPos())
                .lies(there + 6, down - 14, foot)
                .during(down - 14, down, now -> foot.asPos().withPitch((float) (88 * Math.pow((now - down + 14) / 14.0, 2.2))));
        s.seen(down, () -> { for (int i = 0; i < 3; i++) StageEffects.glint(instance, foot.add(i * 0.7 - 0.7, 0.2, 0.7 + i % 2 * 0.6), 1.4); });
        s.seen(there + 6, () -> Sounds.at(instance, Sounds.Cue.GLASS_SET, foot, 1));
        s.seen(down, () -> Sounds.at(instance, Sounds.Cue.SHATTER, foot, 1));
        for (int i = 0; i < 7; i++) {
            Vec from = foot.add(i * 0.3 - 0.9, 0.15, 0.5 + i * 3 % 7 * 0.22), to = foot.add(i * 0.62 - 1.86, 0.1, 0.4 + i * 4 % 7 * 0.42);
            s.thing(Material.GLASS_PANE, 0.4).flies(down, down + 9 + i % 3, from, to, 0.5 + i % 3 * 0.25).lies(down + 9 + i % 3, down + 170 + i * 5, to);
        }
        for (Folk one : List.of(front, rear)) one.loop("idle").rest(8).face(66, z + 1).rest(6).once("look", 50);
        // The only one who has not touched it comes to have a look.
        wild.until(down + 52).go(66.3, -63.6, SCURRY, "walk").loop("beg").until(down + 96);
        for (Folk one : List.of(front, rear)) one.face(66.3, -63.6).loop("idle").until(down + 84).once("ready", 30).loop("stance").until(down + 136);
        s.ends(down + 136);
        wild.loop("idle").once("alarm", 30).go(66.3, -66.6, SCURRY, "walk").go(62.8, -66.6, SCURRY, "walk");
    }

    /** Skittles on the south avenue. The Boneguards were left behind after the battle, and have found something they are good at. */
    private void skittles() {
        Scene s = new Scene("Skittles", 500);
        Folk player = s.cast("ticktick", 0, 67, 0);
        Folk middle = s.cast("boneguard", 0, 79.5, 180), left = s.cast("boneguard", 1.6, 81.3, 180), right = s.cast("boneguard", -1.6, 81.3, 180);
        s.tells(Tale.SKITTLES, player, middle);
        s.take = new Takes()
                .at(-60, 4.7, 6.2, 83.0, 0.4, 6.1, 78.8).at(0, 4.7, 6.2, 83.0, 0.4, 6.1, 78.8).at(60, 4.7, 6.2, 83.0, 0.4, 6.1, 78.8)
                .at(120, 4.7, 6.2, 83.0, 0.4, 6.1, 78.8).at(180, 4.7, 6.2, 83.0, 0.4, 6.1, 78.8).at(240, 4.7, 6.2, 83.0, 0.1, 6.1, 79.2)
                .at(300, 4.7, 6.2, 83.0, -0.0, 6.1, 79.3).at(360, 4.7, 6.2, 83.0, 0.0, 6.1, 79.3).at(421, 4.7, 6.2, 83.0, -0.2, 6.1, 79.5);
        Vec one = new Vec(0, 5.42, 68.7), two = new Vec(1.1, 5.42, 67.4), behind = new Vec(-3.8, 5.42, 85.2), past = new Vec(4.2, 5.42, 86);
        player.until(0).loop("idle").once("attack", 31).loop("cheer").until(84).loop("idle").until(100).face(4, 82).once("attack", 31);
        middle.until(36).once("death", 36).loop("dead");
        right.until(41).once("death", 36).loop("dead");
        // One of them is still up, and lets everybody know.
        left.until(46).turn(110).rest(16).turn(180).rest(6).loop("cheer").until(216).loop("idle");
        // Then without a ball.
        player.loop("idle").until(176).turn(180).rest(10).face(1.6, 79.6).rest(8).go(1.6, 79.5, SCURRY, "walk").loop("idle");
        int there = player.tick;
        left.until(there - 2).once("death", 36).loop("dead");
        player.rest(6).go(1.4, 76.8, SCURRY, "walk").face(0.6, 81).loop("cheer");
        for (Folk each : List.of(middle, right, left)) each.until(there + 62).loop("idle").once("burst", 24).loop("cheer").until(there + 140).loop("idle");
        s.ends(there + 140);
        player.until(there + 146);
        int back = there + 208;
        // They kick the balls back to it.
        right.until(back - 40).turn(20).rest(20).once("attack", 28);
        left.until(back - 34).turn(-30).rest(20).once("attack", 28);
        s.thing(Material.HEART_OF_THE_SEA, 1).lies(-LEAD, 14, one).flies(14, 35, one, new Vec(-0.2, 5.42, 79), 0).flies(35, 42, new Vec(-0.2, 5.42, 79), new Vec(-1.8, 5.42, 81.4), 0)
                .flies(42, 58, new Vec(-1.8, 5.42, 81.4), behind, 0).lies(58, back, behind).flies(back, back + 44, behind, one, 0).lies(back + 44, 9999, one);
        s.thing(Material.HEART_OF_THE_SEA, 1).lies(-LEAD, 114, two).flies(114, 150, two, past, 0).lies(150, back + 6, past).flies(back + 6, back + 56, past, two, 0).lies(back + 56, 9999, two);
        s.seen(14, () -> Sounds.at(instance, Sounds.Cue.SWING, one, 1));
        s.seen(14, () -> Sounds.at(instance, Sounds.Cue.ROLL, new Vec(0, 5, 73), 1));
        s.seen(35, () -> Sounds.at(instance, Sounds.Cue.STRIKE, new Vec(0, 5.5, 79.5), 1));
        s.seen(42, () -> Sounds.at(instance, Sounds.Cue.STRIKE, new Vec(-1.6, 5.5, 81.3), 0.8));
        s.seen(114, () -> Sounds.at(instance, Sounds.Cue.ROLL, new Vec(2.5, 5, 76), 1));
        s.seen(back, () -> Sounds.at(instance, Sounds.Cue.ROLL, new Vec(-2, 5, 78), 0.8));
        s.seen(back + 6, () -> Sounds.at(instance, Sounds.Cue.ROLL, new Vec(2.5, 5, 77), 0.8));
        player.loop("idle");
    }

    /** A Marrowhound that lives with a Tinguard now, and who of the two fetches the bone. */
    private void fetch() {
        Scene s = new Scene("Who fetches", 560);
        Folk man = s.cast("tinguard", -57, 60, 0), hound = s.cast("marrowhound", -57.8, 62.4, 0);
        s.tells(Tale.FETCH, man);
        s.take = new Takes()
                .at(-60, -61.5, 6.2, 63.7, -56.2, 5.6, 60.7).at(-6, -61.5, 6.2, 63.7, -56.2, 5.6, 60.7).at(48, -61.5, 6.2, 63.7, -56.2, 5.6, 60.7)
                .at(102, -61.6, 6.2, 63.6, -56.3, 5.6, 60.8).at(156, -62.1, 6.2, 63.3, -56.9, 5.7, 60.3).at(210, -62.8, 6.2, 63.0, -57.9, 5.8, 59.6)
                .at(264, -62.5, 6.2, 63.2, -57.4, 5.8, 59.9).at(318, -61.7, 6.2, 63.5, -56.4, 5.7, 60.7).at(372, -61.7, 6.2, 63.4, -56.3, 5.6, 60.7)
                .at(426, -62.0, 6.2, 62.2, -57.2, 5.7, 58.5).at(480, -61.6, 6.2, 62.4, -56.5, 5.7, 59.1).at(534, -61.4, 6.2, 63.5, -56.0, 5.6, 60.8)
                .at(588, -61.5, 6.2, 63.7, -56.2, 5.6, 60.7).at(644, -61.5, 6.2, 63.7, -56.2, 5.6, 60.7);
        double bx = -61.8, bz = 57.7;
        Vec hand = new Vec(-57.5, 6.6, 59.7), there = new Vec(bx, 5.25, bz);
        man.face(-57.8, 62.4).until(-20).once("greet", 34).face(bx, bz).rest(8).once("ready", 30);
        hound.face(-57, 60).loop("idle").until(44).face(bx, bz).rest(40).face(-57, 60);
        // Well?
        man.until(76).face(-57.8, 62.4).rest(8).once("greet", 34).rest(10).go(bx + 0.7, bz + 0.36, WALK, "walk").loop("idle").rest(14);
        hound.loop("cheer").until(150).loop("idle").face(bx, bz);
        int got = man.tick - 6;
        man.go(-57, 60, WALK, "walk").loop("idle").face(-57.8, 62.4).rest(12);
        hound.until(man.tick - 40).face(-57, 60).loop("cheer").until(man.tick + 14).loop("idle");
        man.face(bx, bz).rest(8).once("ready", 30);
        int second = man.tick - 12;
        hound.until(second + 6).face(bx, bz);
        // He knows how this goes by now. He is wrong.
        man.rest(24).face(-57.8, 62.4).rest(16).face(bx, bz).rest(4);
        hound.until(man.tick - 4);
        man.go(-58.3, 59.33, WALK, "walk").loop("idle").rest(2);
        hound.go(-61.0, 60.4, LOPE, "run").go(bx + 0.41, bz + 1.39, LOPE, "run");
        int taken = hound.tick;
        hound.go(-61.6, 55.6, LOPE, "run").go(-59.4, 54.6, LOPE, "run").go(-56.4, 55.2, LOPE, "run").go(-54.4, 57.4, LOPE, "run").go(-54.0, 60.2, LOPE, "run").go(-55.2, 62.4, LOPE, "run").go(-57.8, 62.4, LOPE, "run").loop("idle").face(-57, 60);
        int home = hound.tick + 6;
        man.once("alarm", 36).face(-55, 57).rest(6).go(-57, 60, WALK, "walk").face(-57.8, 62.4).loop("cheer").rest(76).loop("idle").once("greet", 34);
        hound.rest(16).loop("cheer").until(man.tick);
        s.ends(man.tick);
        Vec feet = new Vec(-57.4, 5.25, 61.0);
        s.thing(Material.BONE, 0.75).held(-LEAD, 32, man, 0.55, 1.15).flies(32, 52, hand, there, 2.6).lies(52, got, there).held(got, second, man, 0.55, 1.15)
                .flies(second, second + 20, hand, there, 2.6).lies(second + 20, taken, there).held(taken, home, hound, 1.45, 0.75).flies(home, home + 6, new Vec(-57.4, 5.75, 61.0), feet, 0).lies(home + 6, man.tick - 20, feet).flies(man.tick - 20, man.tick - 8, feet, new Vec(-57.2, 6.15, 60.5), 0).held(man.tick - 8, 9999, man, 0.55, 1.15);
        for (int i : new int[]{32, second}) { s.seen(i, () -> Sounds.at(instance, Sounds.Cue.SWING, hand, 1)); s.seen(i + 20, () -> Sounds.at(instance, Sounds.Cue.STRIKE, there, 0.35)); }
        s.seen(home + 6, () -> Sounds.at(instance, Sounds.Cue.STRIKE, feet, 0.35));
    }

    /** A Tollkeeper who still wants his toll, and somebody who has nothing. */
    private void toll() {
        Scene s = new Scene("The toll", 560);
        Folk keeper = s.cast("tollkeeper", 0.5, -113.6, 0);
        s.tells(Tale.TOLL, keeper);
        s.take = new Takes()
                .at(-60, 0.5, 6.9, -104.8, -0.1, 6.5, -110.7).at(0, 0.5, 6.9, -104.8, -0.5, 6.3, -110.7).at(60, 0.5, 6.9, -104.8, 0.3, 6.5, -110.8)
                .at(120, 0.5, 6.9, -104.8, 0.2, 6.6, -110.8).at(180, 0.5, 6.9, -104.8, -0.4, 6.3, -110.7).at(240, 0.5, 6.9, -104.8, -0.7, 6.1, -110.6)
                .at(300, 0.5, 6.9, -104.8, -1.7, 5.6, -110.4).at(360, 0.5, 6.9, -104.8, -1.8, 5.5, -110.3).at(420, 0.5, 6.9, -104.8, -0.8, 6.0, -110.6)
                .at(480, 0.5, 6.9, -104.8, 0.3, 6.5, -110.8).at(540, 0.5, 6.9, -104.8, 0.8, 6.7, -110.8).at(600, 0.5, 6.9, -104.8, 0.8, 6.7, -110.8);
        Folk rich = s.cast("ticktick", -2.4, -104.6, 180), poor = s.cast("ticktick", -4.6, -102.6, 180);
        Vec palm = new Vec(0.5, 6.7, -112.4);
        double aside = 2.45;
        // One pays, and he makes way.
        rich.until(-40).go(-0.9, -109.8, SCURRY, "walk").rest(40);
        s.thing(Material.GOLD_NUGGET, 0.8).flies(4, 16, new Vec(-0.9, 6, -110.8), palm, 0.9);
        keeper.until(22).go(aside, -113.6, TOLL, "walk").loop("idle").turn(80);
        rich.until(68).go(-0.9, -119.4, SCURRY, "walk").go(-2.4, -121.6, SCURRY, "walk").face(-1, -113).loop("life");
        keeper.until(112).go(0.5, -113.6, TOLL, "walk").loop("idle").turn(0);
        // The other one has got nothing.
        poor.until(128).go(-0.9, -109.8, SCURRY, "walk").loop("beg").until(244);
        keeper.until(190).turn(-28).rest(12).turn(28).rest(12).turn(-28).rest(12).turn(0);
        poor.loop("idle").rest(10).go(-1.4, -106.6, SCURRY, "walk").loop("idle");
        // He looks round. Nobody has seen it.
        keeper.until(284).turn(-75).rest(20).turn(75).rest(24).turn(10).rest(12);
        int gift = keeper.tick;
        Vec found = new Vec(-1.2, 5.3, -107.9);
        poor.until(gift + 14).turn(180).loop("cheer").until(gift + 62).loop("idle").go(-0.9, -109.8, SCURRY, "walk").rest(22);
        int pays = poor.tick - 18;
        s.thing(Material.GOLD_NUGGET, 0.8).flies(gift, gift + 14, palm, found, 1.2).lies(gift + 14, gift + 60, found).held(gift + 60, pays, poor, 0.9, 0.55).flies(pays, pays + 12, new Vec(-0.9, 6, -110.8), palm, 0.9);
        keeper.until(pays + 16).go(aside, -113.6, TOLL, "walk").loop("idle").turn(80);
        poor.until(pays + 62).go(-0.9, -119.4, SCURRY, "walk").face(-2.4, -121.6).loop("cheer").rest(44);
        s.ends(poor.tick);
        rich.until(poor.tick - 40).face(-0.9, -119.4).loop("cheer").until(poor.tick + 6);
        // They come back the same way, one after the other, while the way is still clear.
        keeper.until(rich.tick + 74);
    }

    /** A Shroud that would like to frighten somebody. */
    private void ghost() {
        Scene s = new Scene("The ghost", 380);
        Folk ghost = s.cast("shroud", -68, -66, -45);
        Folk crab = s.cast("brassclaw", 1.2f, -61, -59.5, -45).loop("nibble");
        s.tells(Tale.GHOST, crab);
        s.take = new Takes()
                .at(-60, -57.5, 7.0, -55.5, -61.8, 6.6, -59.7).at(-6, -57.5, 7.0, -55.5, -62.2, 6.2, -59.3).at(48, -57.5, 7.0, -55.5, -62.4, 5.9, -58.9)
                .at(102, -57.5, 7.0, -55.5, -62.4, 5.9, -59.0).at(156, -57.5, 7.0, -55.5, -62.0, 5.9, -59.5).at(210, -57.5, 7.0, -55.5, -61.1, 6.0, -60.3)
                .at(264, -57.5, 7.0, -55.5, -60.7, 6.8, -60.6).at(354, -57.5, 7.0, -55.5, -61.8, 6.6, -59.6);
        Folk last = s.cast("ticktick", -65, -56.6, -90).loop("life");
        ghost.until(-20).go(-62, -64, 0.1, "walk").face(-61, -59.5).loop("idle").rest(10).once("attack", 40).rest(8);
        // It looks round, and goes on eating.
        crab.until(98).turn(166).loop("idle").rest(26).turn(-45).loop("nibble").until(178);
        ghost.until(136).once("attack", 40).rest(4);
        crab.turn(166).loop("cheer").until(236).turn(-45).loop("nibble");
        // Meanwhile there is somebody behind it.
        last.until(150).go(-67.2, -61.2, SCURRY, "walk").go(-64.8, -66, SCURRY, "walk").face(-62, -64).loop("idle");
        ghost.loop("idle").until(214).turn(126).rest(18);
        last.until(222).once("attack", 31).loop("cheer").until(330);
        ghost.once("hit", 10).loop("walk").flyHome(84, new Vec(-62, 5, -64), new Vec(-60.2, 9.5, -65.6), new Vec(-62.4, 12.5, -70), new Vec(-67, 11.5, -71.4), new Vec(-69.4, 8, -69), new Vec(-68, 5, -66)).loop("idle");
        crab.until(262).turn(166).loop("cheer").until(330);
        s.ends(crab.tick);
    }

    /** Somebody sweeps the terrace by the lake, and somebody else keeps dropping melon there. */
    private void sweeper() {
        Scene s = new Scene("The sweeper on the terrace", 470);
        Folk man = s.cast("tinguard", 126.6, -3.6, 75).loop("sweep"), imp = s.cast("ticktick", 129.2, -6.2, 60).loop("life");
        s.tells(Tale.SWEEPER, man);
        s.take = new Takes()
                // From the back of the terrace, over the parapet: the lake is what it is about.
                .at(-60, 123.6, 9.1, -6.8, 128.8, 5.6, -4.6).at(100, 123.6, 9.1, -6.8, 128.9, 5.6, -4.6).at(250, 123.6, 9.1, -6.8, 129.2, 5.8, -4.7)
                .at(340, 123.6, 9.1, -6.8, 129.5, 6.0, -4.8).at(545, 123.6, 9.1, -6.8, 128.8, 5.6, -4.7);
        Thing first = s.thing(Material.MELON_SLICE, 0.6), second = s.thing(Material.MELON_SLICE, 0.6), third = s.thing(Material.MELON_SLICE, 0.6);
        // It lets a slice drop. He turns round, and sweeps it into the lake. The same again.
        int from = 6;
        for (Thing slice : List.of(first, second)) {
            Vec floor = new Vec(128.4, 5.25, slice == first ? -4.6 : -4.9), lake = new Vec(134.5, -3, -4.8);
            int lies = from + 12;
            slice.held(from - 14, from, imp, 1.2, 0.7).flies(from, lies, new Vec(128.1, 5.8, -5.7), floor, 0.9);
            s.seen(lies, () -> Sounds.at(instance, Sounds.Cue.FLOP, floor, 0.4));
            s.seen(lies + 14, () -> Sounds.at(instance, Sounds.Cue.SNICKER, new Vec(129.2, 5.8, -6.2), 1));
            imp.until(from - 34).face(126.6, -3.6).loop("idle").until(lies + 4).turn(-20).loop("life");
            man.until(lies + 10).loop("idle").face(128.4, floor.z()).rest(16).go(127.4, floor.z() + 0.5, WALK, "walk").face(128.4, floor.z()).loop("sweep").rest(34);
            int swept = man.tick - 6;
            slice.lies(lies, swept, floor).flies(swept, swept + 24, floor, lake, 7.6);
            s.seen(swept, () -> Sounds.at(instance, Sounds.Cue.SWING, floor, 1));
            s.seen(swept + 24, () -> Sounds.at(instance, Sounds.Cue.SPLASH, lake, 0.35));
            man.go(126.6, -3.6, WALK, "walk").turn(75).loop("sweep");
            from = man.tick + 14;
        }
        // The third time he does not wait for it.
        imp.until(from - 30).face(126.6, -3.6).loop("idle");
        man.until(from - 8).loop("idle").face(129.2, -6.2);
        imp.until(from + 6).once("alarm", 34).loop("beg");
        man.rest(26).go(127.8, -4.65, WALK, "walk").loop("sweep").rest(34);
        int gone = man.tick - 6;
        Vec here = new Vec(129.2, 5, -6.2), under = new Vec(135, -6, -5.4);
        imp.until(gone).once("hit", 2).fly(gone, gone + 30, here, new Vec(130.6, 8.2, -6.0), new Vec(133, 6.4, -5.6), under);
        third.held(from - 14, gone + 26, imp, 1.2, 0.7);
        s.seen(gone, () -> Sounds.at(instance, Sounds.Cue.SWING, here, 1.4));
        s.seen(gone + 24, () -> Sounds.at(instance, Sounds.Cue.SPLASH, new Vec(134, -3, -5.4), 0.7));
        man.rest(24).loop("cheer").rest(44).loop("idle").turn(75).rest(4).loop("sweep").rest(22);
        // The lake gives it back.
        int back = man.tick - 18;
        Vec again = new Vec(126.9, 5.25, -5.7);
        third.flies(back, back + 26, new Vec(134, -3, -5.4), again, 6.5).lies(back + 26, back + 130, again);
        s.seen(back + 26, () -> Sounds.at(instance, Sounds.Cue.FLOP, again, 0.6));
        man.until(back + 30).loop("idle").face(again.x(), again.z()).rest(14).once("alarm", 40);
        s.ends(man.tick);
        man.loop("idle").rest(50);
        imp.until(man.tick).loop("walk").flyHome(40, under, new Vec(133.4, 5.5, -5.6), new Vec(131, 8, -6.0), here).loop("idle");
    }

    /** Once round the monument, against somebody who has understood what counts. */
    private void race() {
        Scene s = new Scene("The race round the monument", 440);
        double lane = 7.8, line = Math.atan2(0.7, lane);
        double startX = Math.cos(line) * lane, startZ = Math.sin(line) * lane;
        Folk judge = s.cast("tinguard", 5.35, 0.1, -100), runner = s.cast("ticktick", startX, startZ, 180).loop("cheer"), crab = s.cast("brassclaw", 12.7, 2.2, 180);
        s.tells(Tale.RACE, runner, crab);
        s.take = new Takes()
                .at(-60, 16.6, 4.7, -8.0, 8.9, 2.2, 0.6).at(60, 16.6, 4.7, -8.0, 8.7, 2.3, 0.4).at(160, 16.4, 4.6, -7.8, 9.0, 2.1, 0.8)
                .at(300, 16.0, 4.4, -7.2, 8.8, 1.9, 1.0).at(520, 15.4, 4.2, -6.5, 8.6, 1.8, 1.0);
        // The line, in black and white, is always there.
        for (int x = 7; x <= 15; x++) instance.setBlock(x, 1, -1, x % 2 == 0 ? Block.BLACK_CARPET : Block.WHITE_CARPET);
        judge.until(-26).once("greet", 32).loop("idle");
        runner.until(6);
        for (int k = 1; k <= 24; k++) {
            double at = line - Math.toRadians(15 * k);
            runner.go(k == 24 ? startX : Math.cos(at) * lane, k == 24 ? startZ : Math.sin(at) * lane, SCURRY, "walk");
        }
        int home = runner.tick;
        // It goes over the line, has a look at how far that is, and goes back over it.
        crab.until(14).go(12.7, -2.0, CRAB, "walk").loop("idle").face(2, -8).rest(28).face(8, 0).rest(12);
        crab.go(12.0, 2.7, CRAB, "walk").face(7.8, 0.7);
        int won = crab.tick;
        judge.until(won - 40).face(12.0, 2.7).until(won + 4).once("look", 30);
        crab.loop("cheer").until(won + 62);
        // On a block of gold beside the judge, until somebody has won it.
        Vec stand = new Vec(6.0, 1.95, -1.3), floor = new Vec(9.9, 1.25, 1.75);
        int gets = won + 36;
        s.thing(Material.GOLD_BLOCK, 0.6).standing().lies(-LEAD, 9999, new Vec(stand.x(), 1, stand.z()));
        Thing prize = s.thing(Material.GOLDEN_APPLE, 0.7);
        prize.lies(-LEAD, gets, stand).flies(gets, gets + 18, stand, floor, 1.4).lies(gets + 18, home + 150, floor);
        crab.loop("nibble");
        for (int i = won + 74; i < home + 100; i += 45) s.seen(i, () -> Sounds.at(instance, Sounds.Cue.MUNCH, floor, 0.7));
        // First! It asks for the prize, and sees who has it.
        judge.until(home - 30).face(startX, startZ);
        runner.loop("cheer").rest(44).face(5.6, 0.2).loop("beg").rest(26);
        judge.until(runner.tick - 14).face(12.0, 2.7).once("look", 40).loop("idle");
        runner.face(12.0, 2.7).rest(10).once("alarm", 36).loop("sleep").rest(44);
        s.ends(runner.tick);
        judge.until(runner.tick); crab.until(runner.tick + 20);
        runner.rest(30).loop("idle").rest(16);
    }

    /** Two Boneguards who guard the palace now and may not move, and somebody who would like to see them do it. */
    private void guards() {
        Scene s = new Scene("The palace guards", 480);
        Folk north = s.cast("boneguard", -55.7, -3.4, -90), south = s.cast("boneguard", -55.7, 3.6, -90);
        s.tells(Tale.GUARDS, north, south);
        // From the front: it is between the camera and them, and turns its back on them to look at us.
        s.take = new Takes().at(-60, -46.9, 5.2, 0.1, -54.4, 4.8, 0.1).at(200, -47.3, 5.1, 0.1, -54.4, 4.8, 0.1).at(520, -47.8, 5.1, 0.1, -54.4, 4.8, 0.1);
        // It stays in the middle of the landing, clear of the steps on both sides of it.
        Folk tease = s.cast("ticktick", -51.45, -7.4, 0);
        tease.until(-30).go(-51.45, -3.4, SCURRY, "walk").face(-55.7, -3.4).loop("cheer").until(50).go(-51.45, 3.6, SCURRY, "walk").face(-55.7, 3.6).loop("beg").until(98).loop("cheer").until(140);
        // Nothing. It gives up, and turns its back on them.
        tease.loop("idle").rest(14).go(-51.45, 0.1, SCURRY, "walk").turn(-90).loop("idle").until(250).face(-55.7, 0.1).until(300).turn(-90).until(352);
        for (Folk one : List.of(north, south)) {
            int late = one == north ? 0 : 4;
            double other = one == north ? -48 : -132;
            one.until(194 + late).turn(other).loop("cheer").until(246 + late / 2).turn(-90).loop("idle");
            one.until(318 + late).turn(other).loop("cheer").until(372 + late);
            // Too late. They stand still for a moment, and then all three laugh.
            one.turn(-90).loop("idle").until(406 + late).turn(other).loop("cheer").until(480);
            for (int i : new int[]{246, 372}) s.seen(i, () -> Sounds.at(instance, Sounds.Cue.STRIKE, new Vec(-55.7, 5.5, one == north ? -3.4 : 3.6), 0.5));
        }
        // Caught.
        tease.face(-55.7, 0.1).rest(10).once("alarm", 34).loop("cheer").until(440);
        s.ends(tease.tick + 6);
        tease.until(480);
    }

    // ---------------------------------------------------------------- everybody else

    /** Those with a place of their own in the street, wherever no story is in the way. */
    private void neighbours() {
        int sweepers = 0, benches = 0;
        var stories = places();
        for (City.Spot spot : City.spots()) {
            double cos = Math.cos(Math.toRadians(spot.yaw())), sin = Math.sin(Math.toRadians(spot.yaw()));
            if (stories.stream().anyMatch(p -> p.distance(new Vec(spot.x(), 0, spot.z())) < 2.6)) continue;
            switch (spot.kind()) {
                case "corner" -> new Scene("corner", 400).talkers(spot.x(), spot.z(), spot.yaw());
                case "bench" -> {
                    boolean sits = benches++ % 2 == 0;   // on the seat, or asleep in front of it
                    double back = sits ? 0.64 : 0;
                    new Scene("bench", 400).cast(sits ? "tinguard" : "ticktick", spot.x() + sin * back, spot.z() - cos * back, spot.yaw()).loop(sits ? "sit" : "sleep");
                }
                case "stall" -> new Scene("stall", 400).cast("brassclaw", spot.x(), spot.z(), spot.yaw()).loop("nibble");
                case "workbench" -> new Scene("workbench", 400).cast("tinguard", spot.x(), spot.z(), spot.yaw()).loop("tinker");
                case "railing" -> new Scene("railing", 400).cast("ticktick", spot.x() + sin * 0.95, spot.z() - cos * 0.95, spot.yaw()).loop("life");
                case "door" -> { if (sweepers++ % 2 == 0) new Scene("door", 400).cast("tinguard", spot.x(), spot.z(), spot.yaw()).loop("sweep"); }
                default -> {}
            }
        }
    }

    /** Up and down where there is no story, each at its own time: on the bridge, in the street, and in the quarters on both sides of the square. */
    private void strollers() {
        double[][] walks = {{180, 10.5, 158, 9.6}, {161, 15.6, 182, 14.6}, {60, -2.6, 72, -2.4}, {76, 15, 89, 13.6}, {48, -56, 60, -55.5}, {76, -53.8, 50, -53.4}, {74, 57.6, 49, 57.6}, {47, 52, 60, 54}, {81, -43, 99, -41.5}};
        for (double[] walk : walks) {
            Folk one = new Scene("stroller", 0).cast("tinguard", walk[0], walk[1], 0);
            one.rest((int) walk[0] % 9 * 12).go(walk[2], walk[3], WALK, "walk").loop("idle").once("look", 60);
        }
    }

    /** The square: strolling, chatting, sweeping and napping, as in the film's first minute, but in smaller numbers and there and back. */
    private void square() {
        int begin = 1 - Stage.INTRO;
        var citizens = new Citizens(begin);
        // The stories have their ground to themselves.
        for (Point p : places()) if (Math.hypot(p.x(), p.z()) < 60) citizens.post(new Citizens.Role("", 1.5, 0.1, 0.1, p.x() + 0.05, p.z(), 0), p.x(), p.z(), 0, "idle");
        for (int i = 0; i < 25; i++) {
            if (i == 16 || i == 19 || i > 21) continue;   // they are in the race round the monument, and on the terrace
            String name = i % 8 == 3 ? "brassclaw" : i % 3 == 1 ? "ticktick" : "tinguard";
            double angle = i * 2.4, far = 15 + i * 29 % 32, x = Math.cos(angle) * far, z = Math.sin(angle) * far;
            double room = name.equals("brassclaw") ? 2.1 : name.equals("tinguard") ? 0.75 : 1, pace = name.equals("tinguard") ? WALK : name.equals("ticktick") ? 0.08 : CRAB;
            var party = new ArrayList<Citizens.Role>();
            for (int k = 0; k < (name.equals("tinguard") && i % 6 != 0 ? 2 : 1); k++) party.add(new Citizens.Role(name, room, pace, 0.27, x + k * 2, z, 0));
            Scene s = new Scene("square", 0);
            var plans = citizens.plan(party);
            int end = plans.stream().mapToInt(plan -> plan.acts.stream().filter(act -> act.clip().equals("alarm")).findFirst().orElseThrow().from()).min().orElseThrow();
            for (Citizens.Plan plan : plans) s.cast(name, plan.x, plan.z, plan.acts.getFirst().yaw()).thereAndBack(plan.acts, begin, end - 6, pace);
        }
    }

    /** Every place somebody has a part in so far. */
    private List<Point> places() {
        var places = new ArrayList<Point>();
        for (Scene scene : scenes) for (Folk one : scene.cast) {
            places.add(new Vec(one.x, 0, one.z));
            for (Step step : one.way) {
                double far = Math.hypot(step.tx - step.x, step.tz - step.z);
                for (double d = 0; d <= far; d += 1.5) places.add(new Vec(step.x + (step.tx - step.x) * d / far, 0, step.z + (step.tz - step.z) * d / far));
            }
        }
        return places;
    }

    // ---------------------------------------------------------------- how a scene works

    /** One story. Its ticks count from the first after its {@link #LEAD}. */
    final class Scene {
        final String name;
        /** When it is over, at the earliest; and when it begins again. */
        private final int length;
        private int cycle, now = -LEAD;
        private final List<Folk> cast = new ArrayList<>();
        private int last;
        private final List<Thing> things = new ArrayList<>();
        private final Map<Integer, List<Runnable>> happenings = new HashMap<>();

        Scene(String name, int length) { this.name = name; this.length = length; scenes.add(this); }

        /** It is one of the {@link Anecdotes}, and where these are is where it happens. */
        void tells(Tale tale, Folk... those) {
            tales.add(new Anecdotes.Scene(tale, () -> java.util.Arrays.stream(those).filter(one -> one.out).map(one -> one.actor.model().getPosition()).toList()));
            told.put(tale, this);
        }
        /** The film of it, for whoever comes near: see {@link Film}. */
        Takes take;
        int now() { return now; }
        /** When the film is over: a moment after the last beat. */
        int end() { return last + AFTER; }
        /** It has only just begun. */
        boolean begins() { return now > -LEAD && now <= JOIN - LEAD; }
        /** From its first moment, wherever it was: everybody is where they begin. */
        void begin() {
            if (!begins()) home();
        }
        private void home() {
            now = -LEAD;
            cast.forEach(Folk::hide);
            things.forEach(Thing::hide);
        }
        /** Its last beat is over at this tick. */
        void ends(int tick) { last = tick; }
        Folk cast(String name, double x, double z, double yaw) { return cast(name, size(name), x, z, yaw); }
        Folk cast(String name, float scale, double x, double z, double yaw) { Folk one = new Folk(name, scale, x, z, yaw); cast.add(one); return one; }
        Thing thing(Material what, double size) { Thing one = new Thing(this, what, size); things.add(one); return one; }
        /** Runs on a tick of the scene. */
        void when(int tick, Runnable what) { happenings.computeIfAbsent(tick, _ -> new ArrayList<>()).add(what); }
        /** Runs when the client draws the creatures of that tick, which are shown a little late. */
        void seen(int tick, Runnable what) { when(tick, () -> Stage.later(cast.getFirst().actor.model().getVisualLagTicks(), what)); }

        void passer(double x, double z, double tx, double tz) { cast("tinguard", x, z, Citizens.yaw(tx - x, tz - z)).go(tx, tz, WALK, "walk").loop("idle").rest(80); }
        void talkers(double x, double z, double yaw) {
            double cos = Math.cos(Math.toRadians(yaw)), sin = Math.sin(Math.toRadians(yaw));
            for (int side = -1; side <= 1; side += 2) cast("tinguard", x + cos * side * 1.05, z + sin * side * 1.05, yaw + side * 75).rest(side < 0 ? 0 : 35).loop("chat").stay();
        }

        private Instance instance() { return instance; }

        /** Sends everybody home. */
        private void close() {
            for (Folk one : cast) { one.perch = one.level; one.home(); cycle = Math.max(cycle, one.tick); }
            cycle = Math.max(cycle, length) + 30;
        }

        private void step(List<Pos> people) {
            if (now >= cycle) now = -LEAD;
            for (Folk one : cast) one.step(now, people);
            happenings.getOrDefault(now, List.of()).forEach(Runnable::run);
            for (Thing one : things) one.step(now);
            now++;
        }
    }

    private static float size(String name) {
        return switch (name) { case "tinguard" -> 0.95f; case "ticktick" -> 1.25f; case "brassclaw" -> 1.5f; case "boilermaw" -> 1.15f;
            case "boneguard" -> 1.2f; case "marrowhound" -> 1.15f; case "bombard" -> 0.95f; case "tollkeeper", "shroud" -> 1.1f; default -> 1; };
    }

    /** One line of a script, from a tick of the scene on. */
    private record Cue(int tick, String clip, boolean once, boolean move, double x, double z, double dx, double dz, double yaw) {}
    /** One stretch of somebody's way, to go back on. */
    private record Step(double x, double z, double tx, double tz, double pace, String clip) {}
    private record Flight(int from, int to, Vec[] route) {
        Vec along(double t) {
            t = Math.max(0, Math.min(1, t)) * (route.length - 1);
            int i = Math.min(route.length - 2, (int) t);
            t -= i;
            Vec a = route[Math.max(0, i - 1)], b = route[i], c = route[i + 1], d = route[Math.min(route.length - 1, i + 2)];
            return b.mul(2).add(c.sub(a).mul(t)).add(a.mul(2).sub(b.mul(5)).add(c.mul(4)).sub(d).mul(t * t)).add(b.mul(3).sub(a).sub(c.mul(3)).add(d).mul(t * t * t)).mul(0.5);
        }
    }

    /** Somebody with a script, written in order: every line begins where the last one ended. */
    final class Folk {
        final Stage.Actor actor;
        final String name;
        private final List<Cue> script = new ArrayList<>();
        private final List<Step> way = new ArrayList<>();
        private final List<Flight> flights = new ArrayList<>();
        private final double homeYaw;
        private String first = "idle";
        private int tick = -LEAD, next;
        private double x, z, yaw;
        private double hereX, hereZ, floor, stepX, stepZ, want, shown;
        private boolean out, stays, lands;
        /** How far it has stepped aside for somebody. */
        private Vec aside = Vec.ZERO;
        /** What it pulls behind it. */
        Stage.Actor cart;
        private boolean rolling;
        /** Kept at this height instead of on the ground. */
        double level = Double.NaN;
        private double perch;
        private String loop = "";

        Folk(String name, float scale, double x, double z, double yaw) {
            this.name = name; this.x = x; this.z = z; this.yaw = homeYaw = yaw;
            String model = name + ".bbmodel";
            if (Life.this.cast.merge(name, 1, Integer::sum) > Stage.instances(model)) throw new IllegalStateException("Too many in the city: " + name);
            actor = stage.borrow(model, "idle", 0, -31, 0, 0, scale);
            script.add(new Cue(tick, "", false, true, x, z, 0, 0, yaw));
        }

        private Folk line(String clip, boolean once, boolean move, double dx, double dz) {
            script.add(new Cue(tick, clip, once, move, x, z, dx, dz, yaw));
            return this;
        }
        Folk face(double tx, double tz) { return turn(Citizens.yaw(tx - x, tz - z)); }
        Folk turn(double to) { yaw = to; script.add(new Cue(tick, "", false, false, x, z, 0, 0, yaw)); return this; }
        Folk loop(String clip) { if (tick == -LEAD) first = clip; return line(clip, false, false, 0, 0); }
        /** A clip once; the next line comes this many ticks later. */
        Folk once(String clip, int ticks) { line(clip, true, false, 0, 0); tick += ticks; return this; }
        Folk until(int when) { tick = Math.max(tick, when); return this; }
        Folk rest(int ticks) { tick += ticks; return this; }
        /** Walks there, and stands still. Back at a corner of its way, it has not got to go round again on its way home. */
        Folk go(double tx, double tz, double pace, String clip) {
            way.add(new Step(x, z, tx, tz, pace, clip));
            walk(tx, tz, pace, clip);
            for (int i = 0; i < way.size(); i++) if (way.get(i).x == x && way.get(i).z == z) { way.subList(i, way.size()).clear(); break; }
            return this;
        }
        private void walk(double tx, double tz, double pace, String clip) {
            int ticks = Math.max(1, (int) Math.round(Math.hypot(tx - x, tz - z) / pace));
            yaw = Citizens.yaw(tx - x, tz - z);
            line(clip, false, true, (tx - x) / ticks, (tz - z) / ticks);
            tick += ticks; x = tx; z = tz;
            script.add(new Cue(tick, "", false, true, x, z, 0, 0, yaw));
        }
        /** Between two ticks along a smooth line through these places, nose first. */
        void fly(int from, int to, Vec... through) { flights.add(new Flight(from, to, through)); }
        /** Flies home from here in so many ticks, and is on the ground again. */
        Folk flyHome(int ticks, Vec... through) {
            fly(tick, tick + ticks, through);
            lands = true; way.clear();
            tick += ticks; x = through[through.length - 1].x(); z = through[through.length - 1].z();
            script.add(new Cue(tick, "", false, true, x, z, 0, 0, yaw));
            return this;
        }
        /** It is home already, and goes on with what it does. */
        void stay() { stays = true; }

        /** The way it came, back to where it began, and to what it did there. */
        private void home() {
            if (stays) return;
            for (int i = way.size() - 1; i >= 0; i--) { Step step = way.get(i); walk(step.x, step.z, step.pace, step.clip); }
            turn(homeYaw);
            if (!way.isEmpty()) loop("idle").rest(10);
            line(first, false, false, 0, 0);
        }

        /** What a citizen of the film does before the attack, and then the same again the other way round: nobody meets anybody they did not meet before. */
        void thereAndBack(List<Citizens.Act> acts, int begin, int end, double pace) {
            for (int i = 0; i < acts.size(); i++) act(acts, i, begin, end, 1);
            for (int i = acts.size() - 1; i >= 0; i--) act(acts, i, begin, end, -1);
            loop(acts.getFirst().dx() == 0 && acts.getFirst().dz() == 0 ? acts.getFirst().clip() : "idle").stay();
        }
        private void act(List<Citizens.Act> acts, int i, int begin, int end, int way) {
            Citizens.Act act = acts.get(i);
            int ticks = (i + 1 < acts.size() ? Math.min(end, acts.get(i + 1).from()) : end) - act.from();
            if (ticks <= 0) return;
            if (act.dx() == 0 && act.dz() == 0) { turn(act.yaw()).loop(act.clip()).rest(ticks); return; }
            yaw = act.yaw() + (way < 0 ? 180 : 0);
            line(act.clip(), false, true, act.dx() * way, act.dz() * way);
            tick += ticks; x += act.dx() * way * ticks; z += act.dz() * way * ticks;
            script.add(new Cue(tick, "", false, true, x, z, 0, 0, yaw));
        }

        /** A place in front of it and above its feet, where the client draws it now. */
        private Pos seen(double ahead, double up) {
            double a = Math.toRadians(actor.model().getVisualGlobalRotation(0));
            return actor.model().getVisualPosition(0).add(-Math.sin(a) * ahead, up, Math.cos(a) * ahead).withView(0, 0);
        }

        void hide() {
            out = false;
            Stage.hide(actor);
            if (cart != null) Stage.hide(cart);
        }

        void step(int now, List<Pos> people) {
            boolean begins = !out;
            if (begins) { out = true; level = perch; loop = ""; stepX = stepZ = 0; aside = Vec.ZERO; rolling = false; if (cart != null) cart.animations().playRepeat("idle", 0); }
            if (now == -LEAD) next = 0;
            hereX += stepX; hereZ += stepZ;
            while (next < script.size() && script.get(next).tick <= now) {
                Cue cue = script.get(next++);
                if (cue.move) { hereX = cue.x; hereZ = cue.z; stepX = cue.dx; stepZ = cue.dz; }
                want = cue.yaw;
                if (cue.once) actor.animations().playOnce(cue.clip, cue.clip.equals("burst") ? 0 : 4, null);
                else if (!cue.clip.isEmpty()) play(cue.clip, begins ? 0 : 5);
            }
            if (loop.isEmpty()) play("idle", 0);
            for (Flight flight : flights) {
                if (now < flight.from || now > flight.to) continue;
                double t = (now - flight.from) / (double) (flight.to - flight.from), k = t * (0.4 + t * (1.2 - 0.6 * t));
                Vec here = flight.along(k), ahead = flight.along(k + 0.02).sub(flight.along(k - 0.02));
                hereX = here.x(); hereZ = here.z(); level = here.y();
                if (now < flight.to - 8) want = Citizens.yaw(ahead.x(), ahead.z());
                if (now == flight.to && lands) { floor = level; level = Double.NaN; }
            }
            if (Double.isNaN(level)) stepAside(people);
            double atX = hereX + aside.x(), atZ = hereZ + aside.z();
            if (begins) { shown = want; floor = 1 + Stage.height(atX, atZ); }
            double off = ((want - shown) % 360 + 540) % 360 - 180;
            shown += Math.abs(off) < 1 ? off : Math.max(-12, Math.min(12, off * 0.24));
            floor += Math.max(-0.2, Math.min(0.2, 1 + Stage.height(atX, atZ) - floor));
            Pos at = new Pos(atX, Double.isNaN(level) ? floor : level, atZ);
            if (!at.samePoint(actor.model().getPosition())) actor.model().setPosition(at);
            if (Math.abs(shown - actor.model().getGlobalRotation()) > 0.2) actor.model().setGlobalRotation(shown);
            if (cart != null) {
                double a = Math.toRadians(shown), px = atX + Math.sin(a) * 1.8, pz = atZ - Math.cos(a) * 1.8;
                cart.model().setPosition(new Pos(px, 1 + Stage.height(px, pz), pz));
                cart.model().setGlobalRotation(shown);
                boolean rolls = stepX != 0 || stepZ != 0;
                if (rolls != rolling) { rolling = rolls; cart.animations().playRepeat(rolls ? "roll" : "idle", 3); }
            }
        }

        private void play(String clip, int blend) { if (!clip.equals(loop)) { loop = clip; actor.animations().playRepeat(clip, blend); } }

        /** On its way it goes round whoever stands in it, and not through their eyes, if there is room beside them. */
        private void stepAside(List<Pos> people) {
            if (stepX == 0 && stepZ == 0 && aside.equals(Vec.ZERO)) return;
            double a = Math.toRadians(want), aheadX = -Math.sin(a), aheadZ = Math.cos(a), to = 0, room = 0.8 + 0.35 * size(name);
            for (Pos one : people) {
                double dx = one.x() - hereX, dz = one.z() - hereZ, along = dx * aheadX + dz * aheadZ, right = -dx * aheadZ + dz * aheadX;
                if (along < -1.5 || along > 3.5 || Math.abs(right) > room || Math.abs(one.y() - floor) > 2) continue;
                to = right > 0 ? right - room : right + room;
                if (closed(hereX - aheadZ * to, hereZ + aheadX * to)) to = right > 0 ? right + room : right - room;
                if (closed(hereX - aheadZ * to, hereZ + aheadX * to)) to = 0;
            }
            Vec change = new Vec(-aheadZ * to, 0, aheadX * to).sub(aside);
            double most = Math.max(0.05, 0.5 * Math.hypot(stepX, stepZ)), far = change.length();
            aside = far <= most ? aside.add(change) : aside.add(change.mul(most / far));
        }
    }

    /** Whether there is no room for somebody here. {@link City#blocked} knows the square and the street; elsewhere the blocks tell. */
    private static boolean closed(double x, double z) {
        if (Math.hypot(x, z) <= 62.6 || x >= City.GRID_X + 1) return City.blocked(x, z, 0.35);
        int y = (int) Math.floor(City.height(x, z)) + 1;
        for (double dx = -0.35; dx <= 0.35; dx += 0.7) for (double dz = -0.35; dz <= 0.35; dz += 0.7) {
            int bx = (int) Math.floor(x + dx), bz = (int) Math.floor(z + dz);
            if (!solid(bx, y - 1, bz) || solid(bx, y, bz) || solid(bx, y + 1, bz)) return true;
        }
        return City.OBSTACLES.stream().anyMatch(one -> Math.hypot(x - one[0], z - one[1]) < one[2] + 0.35);
    }
    private static boolean solid(int x, int y, int z) { var block = City.at(x, y, z); return block != null && block.solid(); }

    /** Something small that is part of a scene: it lies somewhere, somebody has it, or it is on its way from one place to another. */
    static final class Thing {
        /** Where it is from a tick on, until another. */
        private record Part(int from, int to, IntFunction<Pos> where) {}
        private final Scene scene;
        private final Material what;
        private final double size;
        private final List<Part> parts = new ArrayList<>();
        /** It stands on its lower edge, does not turn to whoever looks at it, and grows to its size in half a second. */
        private boolean stands;
        /** It is hot. */
        private boolean steams;
        private Entity shown;

        private Thing(Scene scene, Material what, double size) { this.scene = scene; this.what = what; this.size = size; }

        Thing standing() { stands = true; return this; }
        Thing steaming() { steams = true; return this; }
        Thing during(int from, int to, IntFunction<Pos> where) { parts.add(new Part(from, to, where)); return this; }
        Thing lies(int from, int to, Vec at) { return during(from, to, _ -> at.asPos()); }
        Thing flies(int from, int to, Vec a, Vec b, double high) {
            return during(from, to, now -> { double t = (now - from) / (double) (to - from); return a.lerp(b, t).add(0, 4 * high * t * (1 - t), 0).asPos(); });
        }
        /** So far in front of somebody, and so far above their feet. */
        Thing held(int from, int to, Folk by, double ahead, double up) { return during(from, to, _ -> by.seen(ahead, up)); }

        private void step(int now) {
            // The creatures are drawn a little late, and so is this.
            int late = now - scene.cast.getFirst().actor.model().getVisualLagTicks();
            Part part = parts.stream().filter(one -> one.from <= late && late < one.to).findFirst().orElse(null);
            if (part == null) { hide(); return; }
            Pos at = part.where.apply(late);
            if (steams && now % 3 == 0) scene.instance().sendGroupedPacket(new ParticlePacket(Particle.WHITE_SMOKE, false, false, at.x(), at.y() + 0.25, at.z(), 0.06f, 0.05f, 0.06f, 0.01f, 1));
            if (shown != null) { if (!at.equals(shown.getPosition())) shown.teleport(at); return; }
            shown = new Entity(EntityType.ITEM_DISPLAY);
            shown.setNoGravity(true);
            ItemDisplayMeta meta = (ItemDisplayMeta) shown.getEntityMeta();
            meta.setItemStack(ItemStack.of(what));
            meta.setScale(new Vec(stands ? 0.01 : size));
            if (stands) scene.instance().scheduler().buildTask(() -> {
                meta.setNotifyAboutChanges(false);
                meta.setTransformationInterpolationDuration(10);
                meta.setTransformationInterpolationStartDelta(0);
                meta.setScale(new Vec(size));
                meta.setTranslation(new Vec(0, size / 2, 0));
                meta.setNotifyAboutChanges(true);
            }).delay(TaskSchedule.tick(2)).schedule();
            else meta.setBillboardRenderConstraints(AbstractDisplayMeta.BillboardConstraints.CENTER);
            meta.setPosRotInterpolationDuration(2);
            shown.setInstance(scene.instance(), at);
        }
        private void hide() { if (shown != null) { shown.remove(); shown = null; } }
    }

    /** Something small thrown from one place to another. */
    private void toss(Material what, Vec from, Vec to, int ticks, double high) {
        Entity thing = new Entity(EntityType.ITEM_DISPLAY);
        thing.setNoGravity(true);
        ItemDisplayMeta meta = (ItemDisplayMeta) thing.getEntityMeta();
        meta.setItemStack(ItemStack.of(what));
        meta.setScale(new Vec(0.55));
        meta.setBillboardRenderConstraints(AbstractDisplayMeta.BillboardConstraints.CENTER);
        meta.setPosRotInterpolationDuration(2);
        thing.setInstance(instance, from.asPos());
        for (int i = 1; i <= ticks; i++) {
            double t = i / (double) ticks;
            Stage.later(i, () -> thing.teleport(from.lerp(to, t).add(0, 4 * high * t * (1 - t), 0).asPos()));
        }
        Stage.later(ticks + 1, thing::remove);
    }

    /** The street lamp nearest to a place. */
    private Stage.Actor lamp(double x, double z) {
        return stage.actors().stream().filter(actor -> actor.model().getId().equals("lamp.bbmodel"))
                .min(java.util.Comparator.comparingDouble(actor -> actor.home().distance(x, actor.home().y(), z))).orElseThrow();
    }
    private static void light(Stage.Actor lamp, String clip) { lamp.animations().playRepeat(clip, 2); }

    // ---------------------------------------------------------------- playing it

    /** The scene of an anecdote. */
    Scene scene(Tale tale) { return told.get(tale); }

    /** One tick of all of it. {@code people}: the players on foot, for the walkers to go round. */
    void step(List<Pos> people) { for (Scene scene : scenes) scene.step(people); }

    /** Nobody about. The next {@link #step} finds them all at home. */
    void hide() {
        scenes.forEach(Scene::home);
        light(lamp(77.5, -7.5), "idle"); light(lamp(85.5, -7.5), "idle");
    }
}
