package showcase;

import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.kyori.adventure.title.Title;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.entity.GameMode;
import net.minestom.server.entity.Player;
import net.minestom.server.instance.Instance;
import net.minestom.server.instance.block.Block;
import net.minestom.server.network.player.GameProfile;
import net.minestom.server.network.player.PlayerConnection;
import net.minestom.server.potion.Potion;
import net.minestom.server.potion.PotionEffect;
import ca.atlasengine.multipart.ModelEngine;

import java.time.Duration;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

/**
 * Somebody who plays the demo. While they are in control nothing the server does may move them or turn their head;
 * {@link #place} is the only way to do either, for the moment they take over and for the dark.
 */
public final class Visitor extends Player {
    /** The screen fades to black in this many ticks, and back in this many. */
    static final int DUSK = 8, LIFT = 16;
    /** One black glyph as large as any screen: see {@link GpuPack}. */
    private static final Component BLACK = Component.text("\ue000").font(Key.key("wsee", "black"));
    /** How many models somebody new to a world is sent in a tick: starting them all at once makes for one very slow tick. */
    private static final int EACH = 6;

    /** They walk about on their own. */
    boolean control;
    private boolean arrived;
    /** True the first time they have loaded a pack, and never again. */
    boolean arrives() { return !arrived && (arrived = true); }
    /** They have seen the story, or were here on an earlier visit: they may skip it. Nobody else is even offered the command. */
    private boolean before;
    boolean before() { return before; }
    void before(boolean yes) { before = yes; refreshCommands(); }
    private Stage stage;
    private Iterator<Stage.Actor> waiting = List.<Stage.Actor>of().iterator();
    /** Creatures that stand where they do: they do not see them. And those that just came so close. */
    private final Set<Stage.Actor> unseen = new HashSet<>(), close = new HashSet<>(), beyond = new HashSet<>();

    public Visitor(PlayerConnection connection, GameProfile profile) { super(connection, profile); }

    /** The chooser says in the chat what was chosen, which would lie over the picture. */
    @Override public void sendMessage(Component message) {
        if (!PlainTextComponentSerializer.plainText().serialize(message).startsWith("Selected graphics pack")) super.sendMessage(message);
    }

    /** Into another world, to choose a pack for example: what happens on the way there moves nobody who plays. */
    @Override public CompletableFuture<Void> setInstance(Instance to, Pos at) {
        if (to != getInstance()) control = false;
        return super.setInstance(to, at);
    }

    /** Puts them there, looking that way. */
    void place(Pos at) { teleport(at); }

    /** On foot, from now on their own master. */
    void walk(Pos at) {
        place(at);
        setGameMode(GameMode.ADVENTURE);
        setInvulnerable(true);   // a change of game mode ends it
        setAllowFlying(false);
        setFlying(false);
        ModelEngine.stopSpectating(this);
        control = true;
    }

    /** In front of a film. */
    void sit(Pos seat) {
        control = false;
        setGameMode(GameMode.SPECTATOR);
        place(seat);
        unseen.forEach(actor -> actor.model().addViewer(this));
        unseen.clear();
        beyond.forEach(actor -> actor.model().addViewer(this));
        beyond.clear();
    }

    /** Fades to black, stays so, and fades in again. Whoever plays without the shader pack goes blind instead, which begins and ends less softly. */
    void black(int in, int stay) {
        showTitle(Title.title(BLACK, Component.empty(), times(in, stay, LIFT)));
        if (!ModelEngine.getPlayerSettings(this).gpuEnabled()) Stage.later(in, () -> addEffect(new Potion(PotionEffect.BLINDNESS, 0, stay + LIFT)));
    }
    private static Title.Times times(int in, int stay, int out) { return Title.Times.times(Duration.ofMillis(in * 50L), Duration.ofMillis(stay * 50L), Duration.ofMillis(out * 50L)); }
    /** In the line below the title: that one is so large that a sentence does not fit on the screen. */
    void say(String line) { showTitle(Title.title(Component.empty(), Component.text(line, NamedTextColor.GOLD, TextDecoration.BOLD), times(6, 60, 16))); }
    void tell(String line) { sendMessage(Component.text(line, NamedTextColor.GRAY)); }

    /** Has come to a world, and sees its models, a few more every tick. */
    void meet(Stage stage) { leave(); this.stage = stage; waiting = List.copyOf(stage.actors()).iterator(); path = null; off = 0; }
    static int ready(Stage stage) { return stage.actors().size() / EACH + 5; }
    void load() { for (int i = 0; i < EACH && waiting.hasNext(); i++) waiting.next().model().addViewer(this); }

    /** Where they last were on the path, and for how many ticks they have stood or swum off it. */
    private Pos path;
    private int off;
    Pos path() { return path == null ? getPosition() : path; }
    /** True once somebody has been off the path for half a second, or has fallen off the edge. In the air it is not known yet, unless they are
     *  {@link Ground#BEYOND} blocks away from it: who jumps and jumps is hardly ever on the ground. */
    boolean astray() {
        Pos at = getPosition();
        Block feet = getInstance().getBlock(at, Block.Getter.Condition.TYPE);
        boolean swims = feet != null && feet.liquid();
        if (!swims && Ground.holds(at)) { path = at; off = 0; }
        else if (swims || isOnGround()) off++;
        else if (Ground.far(at)) return true;
        return off > 10 || at.y() < DEEP;
    }
    /** Below the water of the lake. */
    private static final int DEEP = -12;
    /** Back to the path, in the dark: as near as can be to where they left it. */
    void back(Predicate<Pos> will) { off = 0; place(Ground.back(path().withYaw(getPosition().yaw()), will)); }
    void leave() { leave(stage, 0, 1); }
    /** The same over some ticks, unless they have left {@code from} already: called with {@code ticks - 1}, and so on down to 0. */
    void leave(Stage from, int left, int ticks) {
        if (stage == null || stage != from) return;
        waiting = List.<Stage.Actor>of().iterator();
        for (int i = left; i < stage.actors().size(); i += ticks) stage.actors().get(i).model().removeViewer(this);
        if (left > 0) return;
        if (stage.camera() != null) stage.camera().removeViewer(this);
        stage = null; unseen.clear(); close.clear(); beyond.clear();
        control = false;
    }

    /**
     * Seen from there, walls near the end of the view distance fade into the sky, but the gears and clocks on them do not:
     * those are not shown until the player is nearer again.
     */
    void horizon(Point eye) {
        double reach = 16 * (effectiveViewDistance() - 1) - 24;   // it counts one chunk more than the client draws
        for (Stage.Actor actor : stage.actors()) {
            if (!WHEELS.contains(actor.model().getId())) continue;
            double far = Math.hypot(actor.home().x() - eye.x(), actor.home().z() - eye.z());
            if (far > reach) { if (beyond.add(actor)) actor.model().removeViewer(this); }
            else if (far < reach - 4 && beyond.remove(actor)) actor.model().addViewer(this);
        }
    }
    private static final Set<String> WHEELS = Set.of("cog.bbmodel", "greatcog.bbmodel", "clock.bbmodel");

    /** On foot nobody is pushed about. But a creature that stays where somebody stands is not shown to them until it has moved on. */
    void clear() {
        if (waiting.hasNext()) return;
        Pos at = getPosition();
        horizon(at);
        for (Stage.Actor actor : stage.actors()) {
            double width = Stage.width(actor);
            if (width == 0) continue;
            Pos there = actor.model().getPosition();
            double far = Math.abs(there.y() - at.y()) > Math.max(2, width) ? 99 : Math.hypot(there.x() - at.x(), there.z() - at.z());
            if (unseen.contains(actor)) { if (far > width + 0.9) { unseen.remove(actor); actor.model().addViewer(this); } }
            else if (far > width + 0.2) close.remove(actor);
            else if (!close.add(actor)) { close.remove(actor); unseen.add(actor); actor.model().removeViewer(this); }
        }
    }

}
