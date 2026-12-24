package showcase;

import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.minestom.server.MinecraftServer;
import net.minestom.server.advancements.FrameType;
import net.minestom.server.advancements.Notification;
import net.minestom.server.command.builder.Command;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.entity.GameMode;
import net.minestom.server.entity.Player;
import net.minestom.server.event.EventNode;
import net.minestom.server.event.GlobalEventHandler;
import net.minestom.server.event.item.ItemDropEvent;
import net.minestom.server.event.player.PlayerBlockBreakEvent;
import net.minestom.server.event.player.PlayerBlockInteractEvent;
import net.minestom.server.event.player.PlayerBlockPlaceEvent;
import net.minestom.server.event.player.PlayerChatEvent;
import net.minestom.server.event.player.PlayerDisconnectEvent;
import net.minestom.server.event.trait.InstanceEvent;
import net.minestom.server.instance.Instance;
import net.minestom.server.timer.TaskSchedule;
import showcase.Anecdotes.Tale;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;

/**
 * The demo. Everybody who joins plays the story first, each in a world of their own: see {@link Story}. Then they come to
 * the city, which all share: it is day there, the little stories go on, and nobody ever attacks it.
 */
public final class Show {
    /** On the long bridge, with the whole city ahead; and in front of the fruit stall, where the story ends. */
    public static final Pos SPAWN = new Pos(152.5, City.height(152.5, 11.5) + 1, 11.5, 90, -3);
    /** Who has collected what, kept over a restart. */
    private static final Path ANECDOTES = Path.of("build/demo-data/anecdotes.txt");
    static final Pos STALL = new Pos(112.2, City.height(112.2, 11.6) + 1, 11.6, 180, 6);
    /** How long it is dark on the way to the city: its land and its models have to be sent. */
    private static final int WAY = 70;
    /** So many ticks somebody is on foot before the next film: to look round, and to go on. */
    private static final int SETTLE = 80;
    /** Between two pictures it is black at least so long. And so long after a film its chime sounds: the picture is there again. */
    private static final int STILL = 12, BRIGHT = 12;

    /** Somebody in the city. */
    private static final class Guest {
        final Visitor player;
        Pos at;
        /** Ticks until the dark lifts and they are on foot. */
        int soon;
        /** What happens once it has gone dark. */
        Runnable then;
        int fade;
        final Panel panel;
        /** Ticks on foot since the last picture that was not theirs. */
        int walked;
        /** The anecdote they watch, or are about to; and the one they have just seen, until its chime has sounded. */
        Tale tale, seen;
        Film film;
        Guest(Visitor player, Pos at, Panel panel) { this.player = player; this.at = at; this.panel = panel; }
    }

    private final Instance world;
    private final Stage stage;
    private final Life life;
    private final Anecdotes anecdotes;
    private final List<Story> stories = new ArrayList<>();
    /** What players do, from any thread, to be dealt with on the next tick. */
    private final Queue<Runnable> asks = new ConcurrentLinkedQueue<>();
    private final Map<Visitor, Guest> guests = new HashMap<>();
    /** Those who are waiting for a story in the city. */
    private final Deque<Visitor> queue = new ArrayDeque<>();
    /** Those who have disconnected in the city, and how many ticks it still takes until nothing holds on to them. */
    private final Map<Visitor, Integer> leaving = new HashMap<>();
    /** Those who are choosing another pack, and where they stood in the city. */
    private final Map<UUID, Pos> choosing = new HashMap<>();
    /** Everybody the city has been told of. */
    private final java.util.Set<UUID> known = new java.util.HashSet<>();
    private long clock;

    public Show(Instance world, List<? extends Instance> stories) {
        this.world = world;
        stage = new Stage(world);
        stage.startCity();
        life = new Life(stage, world);
        anecdotes = new Anecdotes(life.tales(), Anecdotes::wall, ANECDOTES);
        stage.sky.show(Sky.DAY);
        Ground.find();   // now, and not in the middle of a story
        nothingBreaks(world);
        for (Instance one : stories) { nothingBreaks(one); this.stories.add(new Story(one)); }
        GlobalEventHandler events = MinecraftServer.getGlobalEventHandler();
        events.addListener(PlayerDisconnectEvent.class, event -> asks.add(() -> {
            UUID who = event.getPlayer().getUuid();
            choosing.remove(who);
            fought.removeIf(one -> one.getUuid().equals(who));
            if (known.remove(who)) tellCity(Component.text(event.getPlayer().getUsername() + " has left", NamedTextColor.RED));
        }));
        // Whoever is in a story hears nothing of the others.
        events.addListener(PlayerChatEvent.class, event -> event.getRecipients().removeIf(one -> one != event.getPlayer() && (one.getInstance() != world || event.getPlayer().getInstance() != world)));
        MinecraftServer.getSchedulerManager().scheduleTask(this::step, TaskSchedule.tick(1), TaskSchedule.tick(1));
    }

    private static void nothingBreaks(Instance world) {
        EventNode<InstanceEvent> events = world.eventNode();
        events.addListener(PlayerBlockBreakEvent.class, event -> event.setCancelled(true));
        events.addListener(PlayerBlockPlaceEvent.class, event -> event.setCancelled(true));
        events.addListener(PlayerBlockInteractEvent.class, event -> event.setCancelled(true));
        events.addListener(ItemDropEvent.class, event -> event.setCancelled(true));
    }

    /** Everybody who has been here since the server started: they may skip the story when they come again. */
    private final java.util.Set<UUID> been = new java.util.HashSet<>();

    /** Somebody has loaded the pack; from any thread. */
    public void enter(Player player) {
        Visitor visitor = (Visitor) player;
        visitor.black(0, 200);
        visitor.setGameMode(GameMode.SPECTATOR);
        asks.add(() -> {
            if (!visitor.isOnline()) return;
            visitor.before(visitor.before() || visitor.arrives() && !been.add(visitor.getUuid()));   // choosing another pack is not another visit
            Pos place = choosing.remove(visitor.getUuid());
            if (place != null) city(visitor, place); else story(visitor);
        });
    }

    Stage stage() { return stage; }
    Life life() { return life; }
    Instance world() { return world; }
    List<Story> stories() { return stories; }
    Story storyOf(Player player) { return stories.stream().filter(one -> one.player() == player).findFirst().orElse(null); }

    /** Into a story, or, when all of them are taken, into the city until one is free. */
    private void story(Visitor player) {
        Story free = stories.stream().filter(Story::free).findFirst().orElse(null);
        if (free != null && queue.isEmpty()) { play(free, player); return; }
        if (!guests.containsKey(player)) city(player, SPAWN);
        if (!queue.contains(player)) queue.add(player);
    }

    private void play(Story story, Visitor player) {
        Guest guest = guests.remove(player);
        skipped.remove(player);
        if (guest != null) { guest.panel.hide(); player.leave(); }
        story.begin(player, who -> {
            if (!story.givenUp()) { who.before(true); anecdotes.defended(who.getUuid()); }   // else they have not seen it
            boolean skip = skipped.remove(who);
            if (!skip && !story.givenUp()) fought.add(who);
            city(who, skip ? SPAWN : STALL, WAY - Story.LEAVE + 1);
            if (story.givenUp()) who.tell("Your story went to the next visitor. Type /story to play it again.");
        });
    }
    private final java.util.Set<Visitor> skipped = new java.util.HashSet<>();
    /** Those who have seen their story to its end, until they are on foot in the city and are told what to do there. */
    private final java.util.Set<Visitor> fought = new java.util.HashSet<>();

    /** To the city, out of the dark. */
    private void city(Visitor player, Pos at) { city(player, at, WAY); }
    private void city(Visitor player, Pos at, int way) {
        player.black(0, way + 2);
        player.control = false;
        Pos free = at.equals(STALL) ? beside() : at;
        Guest guest = new Guest(player, free, new Panel(player));
        guest.soon = way;
        guests.put(player, guest);
        player.setInstance(world, free).thenRun(() -> { player.setGameMode(GameMode.SPECTATOR); player.setFlying(true); });
        player.meet(stage);
        if (known.add(player.getUuid())) for (Guest other : guests.values())
            if (other.player != player) other.player.sendMessage(Component.text(player.getUsername() + " has joined", NamedTextColor.GREEN));
    }

    /** In front of the stall, side by side with whoever stands there. */
    private Pos beside() {
        for (double aside : new double[]{0, 1.3, -1.3, 2.6, -2.6, 3.9, -3.9}) {
            Pos at = STALL.add(aside, 0, 0);
            if (guests.values().stream().noneMatch(other -> other.player.getPosition().distance(at) < 1.1 || other.soon > 0 && other.at.distance(at) < 1.1)) return at;
        }
        return STALL;
    }

    private void tellCity(Component line) { guests.keySet().forEach(player -> player.sendMessage(line)); }

    private void step() {
        clock++;
        guests.values().removeIf(guest -> {
            if (guest.player.isOnline() && (guest.soon > 0 || guest.player.getInstance() == world)) return false;
            if (guest.player.isOnline()) {   // in the dark, to choose another pack
                choosing.put(guest.player.getUuid(), guest.player.path());
                guest.panel.hide();
                if (guest.film != null) guest.film.gone();
                guest.player.leave();
            } else {
                if (guest.film != null) guest.film.gone();
                leaving.put(guest.player, Story.LEAVE);
            }
            queue.remove(guest.player);
            return true;
        });
        leaving.replaceAll((player, left) -> { player.leave(stage, left - 1, Story.LEAVE); return left - 1; });
        leaving.values().removeIf(left -> left == 0);
        for (Runnable ask; (ask = asks.poll()) != null; ) ask.run();
        for (Story story : stories) {
            story.tick(!queue.isEmpty());
            if (!story.free() || queue.isEmpty()) continue;
            Guest next = guests.get(queue.peek());
            if (next.soon > 0 || next.then != null) continue;
            // First in the queue until it is black, so that nobody who has only just come takes it from them.
            dark(next, () -> { if (story.free()) { queue.remove(next.player); play(story, next.player); } });
        }
        line();
        for (Guest guest : List.copyOf(guests.values())) tick(guest);
        if (guests.isEmpty()) { if (open) { life.hide(); open = false; } return; }
        open = true;
        life.step(guests.keySet().stream().filter(player -> player.control).map(Player::getPosition).toList());
        stage.cruise(clock);
    }
    private boolean open;

    /** What those who wait were last told: their place. */
    private final Map<Visitor, Integer> places = new HashMap<>();
    /** Tells everybody who waits which place they have, once, and again when that has changed. */
    private void line() {
        places.keySet().retainAll(queue);
        int[] left = stories.stream().mapToInt(Story::left).sorted().toArray();
        int place = 0;
        for (Visitor player : queue) {
            if (left[Math.min(place++, left.length - 1)] == 0) continue;   // theirs begins now
            Integer before = places.put(player, place);
            if (before != null && before == place) continue;
            int minutes = Math.max(1, Math.round((left[(place - 1) % left.length] + (place - 1) / left.length * Story.LENGTH) / 1200f));
            player.tell("You're number %d in line, about %d minute%s.%s".formatted(place, minutes, minutes == 1 ? "" : "s", before == null ? " Until then, have a look round the city." : ""));
        }
    }

    private void tick(Guest guest) {
        Visitor player = guest.player;
        player.load();
        if (guest.then != null && --guest.fade <= 0) {
            Runnable then = guest.then;
            guest.then = null;
            if (guest.film != null) { guest.film.close(); guest.film = null; panel(guest); }
            then.run();
            return;
        }
        if (guest.soon > 0) {
            if (--guest.soon == 0 && player.getInstance() == world) {
                // Out of their own story they come right into the first anecdote.
                if (STALL.distance(guest.at) < 5 && anecdotes.hero(player.getUuid()) && !anecdotes.has(player.getUuid(), Tale.STALL) && free(Tale.STALL)) {
                    guest.tale = Tale.STALL;
                    film(guest, guest.at);
                } else {
                    player.walk(guest.at);
                    panel(guest);
                }
            }
            return;
        }
        if (guest.film != null) {
            guest.film.step();
            if (guest.film.left() == Visitor.DUSK && guest.then == null) dark(guest, () -> over(guest));
            return;
        }
        if (clock % 5 == 0) player.clear();
        guest.panel.tick();
        if (clock % 20 == 0) guest.panel.pack();
        guest.walked++;
        if (guest.seen != null && guest.walked == BRIGHT) collected(guest);
        if (guest.walked == BRIGHT && fought.remove(player)) explore(player);
        if (guest.then != null) return;
        if (player.astray()) { dark(guest, () -> player.back(_ -> true)); return; }
        if (!guest.panel.shown() || clock % 5 != 0) return;
        Tale near = anecdotes.find(player.getUuid(), player.getPosition());
        if (near == null || guest.walked < SETTLE || !player.isOnGround() || !free(near)) return;
        guest.tale = near;
        chime(player, Anecdotes.NEAR, anecdotes.from(near, player.getPosition()));
        dark(guest, () -> film(guest, player.path().withView(player.getPosition())));
    }

    private void explore(Visitor player) {
        int left = anecdotes.all() - anecdotes.collected(player.getUuid());
        String find = left == 0 ? "" : left == 1 ? " There is 1 more story to find." : " There are " + left + " more stories to find.";
        player.sendMessage(Component.text("The city is safe. Go and explore it!" + find, NamedTextColor.GOLD));
    }

    /** Nobody watches this one, or somebody has only just begun to. */
    private boolean free(Tale tale) {
        Life.Scene scene = life.scene(tale);
        return scene.begins() || guests.values().stream().noneMatch(other -> other.film != null && other.film.scene == scene);
    }

    /** It is black: the anecdote from its beginning. */
    private void film(Guest guest, Pos at) {
        if (guest.panel.shown()) guest.panel.hide();
        guest.film = new Film(guest.player, world, life.scene(guest.tale), at);
    }
    /** It is black again, and they have seen all of it. */
    private void over(Guest guest) {
        guest.seen = guest.tale;
        guest.walked = 0;
        anecdotes.collect(guest.player.getUuid(), guest.tale);
    }
    private void panel(Guest guest) {
        UUID who = guest.player.getUuid();
        if (anecdotes.hero(who)) guest.panel.show(anecdotes.all(), anecdotes.collected(who));
    }

    /** It is theirs: a chime, the toast, the number and the gear. */
    private void collected(Guest guest) {
        Visitor player = guest.player;
        Tale tale = guest.seen;
        guest.seen = null;
        chime(player, Anecdotes.COLLECTED, anecdotes.from(tale, player.getPosition()));
        player.sendNotification(new Notification(Component.text(tale.title), FrameType.TASK, tale.icon));
        guest.panel.collected();
    }
    /** The client has no volume of its own for this source, only the one for everything. */
    private static void chime(Visitor player, Key sound, Pos from) {
        player.playSound(Sound.sound(sound, Sound.Source.MASTER, 1, 1), from);
        Sounds.chime(player);
    }

    private void dark(Guest guest, Runnable then) {
        guest.player.black(Visitor.DUSK, STILL);
        guest.then = then;
        guest.fade = Visitor.DUSK;
    }

    /** {@code /skip}: out of the story, for those who have been here before. {@code /story}: once more from the beginning. {@code /spawn}: back to the bridge. */
    public Command[] commands() {
        Command skip = command("skip", player -> {
            Story story = storyOf(player);
            if (story != null && player.before() && skipped.add(player)) story.skip();
        });
        skip.setCondition((sender, _) -> sender instanceof Visitor player && player.before());
        return new Command[]{skip, command("story", player -> { if (guests.containsKey(player) && !queue.contains(player)) queue.add(player); }),
                command("spawn", player -> { Guest guest = guests.get(player); if (guest != null && guest.soon == 0 && guest.then == null) dark(guest, () -> player.place(SPAWN)); })};
    }
    private Command command(String name, Consumer<Visitor> what) {
        Command command = new Command(name);
        command.setDefaultExecutor((sender, _) -> { if (sender instanceof Visitor player) asks.add(() -> what.accept(player)); });
        return command;
    }
}
