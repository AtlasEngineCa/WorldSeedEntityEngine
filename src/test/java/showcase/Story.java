package showcase;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.instance.Instance;
import ca.atlasengine.multipart.ModelEngine;

import java.util.function.Consumer;

/**
 * One player's story, in a world of its own: the film in three slices, with that player on foot between them. The morning
 * in the street; then they walk there, the dead come, and everybody runs to the square; the square, up to the charge; then
 * the battle goes on round them; and the last blow, the feast, and the party in the streets. The world is used again for the
 * next player, and does nothing in between.
 */
final class Story {
    enum Part { EMPTY, LOADING, MORNING, WALK, ATTACK, RUN, ARENA, BATTLE, VICTORY, PARTY, LEAVING }

    /** Where a player is while they watch: the camera never leaves the chunks around it, even with a short view distance. */
    static final Pos SEAT = new Pos(40, 14, 0);
    /** Where the film waits while they have a look at the morning, and how long; and where it waits until they are at the square. */
    private static final int PEACE = Street.STRUCK - 12, WALK = 140, WAIT = Stage.KING_IN - 4;
    /** How long after the first of the dead everybody begins to run. */
    private static final int PANIC = Street.MORE - Street.STRUCK + 24;
    /** As near as this to the middle of the square they are there; and the arches they come through stand this far from it. */
    static final double NEAR = 54;
    private static final double ARCHES = 68;
    private static final double GATE = Street.progress(new Pos(ARCHES, 0, 0.5));
    /** The call can be read at least for so long, by those who are at the square already. */
    private static final int CALLED = 60;
    /**
     * Only while somebody waits for a story: whoever has been called and stays where they are is told where to go after a
     * while, and after twice as long their story goes to the next one; so it does after so long on the way altogether.
     */
    private static final int REMIND = 30 * 20, GIVE_UP = 60 * 20, LONGEST = 5 * 60 * 20;
    /** From one player's beginning to the next one's, as it was with ten people one after another. */
    static final int LENGTH = 1720 + Street.EVENING + 285;
    /** And from when they are at the square. */
    private static final int FROM_SQUARE = 570 + Street.EVENING + 285;
    private static final String CALL = "HEAD TO THE CITY CENTER";
    /** The last blow lands at 700. */
    private static final int LAST = 656;
    /** The picture is black at least as long as this after a change, so that everything is in its place. */
    private static final int STILL = 10;

    final Instance world;
    final Stage stage;
    private Visitor player;
    private Consumer<Visitor> after;
    private Part part = Part.EMPTY;
    /** Ticks until the film moves; ticks until the screen is black, and what happens then; ticks on foot so far; ticks until all is bright again. */
    private int wait, soon, ran, dim;
    /** How far they had to go when they were called. */
    private double from;
    private final BossBar bar = BossBar.bossBar(Component.text(CALL, NamedTextColor.GOLD), 0, BossBar.Color.RED, BossBar.Overlay.PROGRESS);
    private Runnable then;
    private Eyes eyes;
    /** Ticks since it began; and since somebody waits for it while its player is on the way: all of them, and those since they last got on. */
    private int age, wanted, idle;
    private Pos last;
    /** Its player did not go on, and somebody else gets it. */
    private boolean givenUp;
    boolean givenUp() { return givenUp; }
    /** How long it will go on, about, if it is played as most play it; from the square on that is known. */
    int left() {
        if (free()) return 0;
        return part.compareTo(Part.ARENA) < 0 ? Math.max(FROM_SQUARE + 100, LENGTH - age) : Math.max(20, Stage.LENGTH - Stage.INTRO - stage.beat());
    }

    Story(Instance world) {
        this.world = world;
        stage = new Stage(world);
        stage.startParked(SEAT);
        stage.camera().setAutoViewable(false);   // the player sees it, however far they sit from it
        stage.sky.show(Sky.DAY);
    }

    Part part() { return part; }
    Visitor player() { return player; }
    boolean free() { return part == Part.EMPTY; }

    /** Their screen is black already. {@code after}: what becomes of them when it is over; it is black again then. */
    void begin(Visitor player, Consumer<Visitor> after) {
        this.player = player; this.after = after;
        age = 0; givenUp = false;
        part = Part.LOADING;
        wait = Math.max(70, Visitor.ready(stage)) + STILL; dim = 0;
        player.black(0, wait + 4);
        player.control = false;
        player.setInstance(world, SEAT).thenRun(() -> player.sit(SEAT));
        player.meet(stage);
    }

    /** Whatever they were doing: the dark, and then the way on. */
    void skip() { dark(this::finish); }

    /** How many ticks the models are put away over, once the player has gone or while it is black for them. All of them in one tick make it slow. */
    static final int LEAVE = 4;
    private int leaving;

    /** The story is over. */
    private void finish() {
        if (eyes != null) { eyes.close(); eyes = null; }
        player.hideBossBar(bar);
        ModelEngine.stopSpectating(player);
        then = null;
        gone();
        enter(Part.LEAVING);
        leaving = LEAVE;
        leave();
    }
    private void leave() {
        leaving--;
        player.leave(stage, leaving, LEAVE);
        stage.park(leaving, LEAVE);
        if (leaving > 0) return;
        stage.sky.show(Sky.DAY);
        Visitor gone = player;
        player = null;
        part = Part.EMPTY;
        if (gone.isOnline() && gone.getInstance() == world) after.accept(gone);
    }

    /** @param waited somebody else would like to have this story */
    void tick(boolean waited) {
        if (part == Part.EMPTY) return;
        if (part == Part.LEAVING) { leave(); return; }
        age++;
        if (!player.isOnline()) { finish(); return; }
        if (part != Part.LOADING && player.getInstance() != world) { player.leave(); finish(); return; }
        player.load();
        if (then != null && --soon <= 0) { Runnable now = then; then = null; now.run(); if (part == Part.LEAVING) return; }
        if (part == Part.LOADING) {
            if (--wait >= STILL && wait <= STILL + Stage.REWIND) stage.rewind(wait - STILL);
            if (wait == STILL) watch();
            if (wait > 0) return;
            enter(Part.MORNING);
            if (player.before()) player.tell("Type /skip to skip the story and go straight to the city");
        }
        if (eyes != null && eyes.step()) control();
        boolean more = stage.step();
        int beat = stage.beat();
        switch (part) {
            case MORNING -> { if (beat == Stage.STREET.to() + 4) eyes = new Eyes(stage, player); }
            case WALK -> {
                walk();
                if (ran == WALK && dim == 0) stage.hold(WAIT);
                if (beat == Street.STRUCK) { enter(Part.ATTACK); stage.strike(player.getPosition()); }
            }
            case ATTACK -> {
                walk();
                if (beat < Street.STRUCK + PANIC || dim > 0) break;
                enter(Part.RUN);
                ran = wanted = idle = 0;
                from = Math.max(10, toGo(player.getPosition()));
                bar.progress(0);
                player.showBossBar(bar);
                player.say(CALL);
            }
            case RUN -> {
                walk();
                Pos at = player.getPosition();
                if (ran % 2 == 0 || toGo(at) == 0) bar.progress((float) Math.clamp(1 - toGo(at) / from, 0, 1));
                if (ran == 90 * 20 && dim == 0) player.say(CALL);
                if (then == null && dim == 0 && ran > CALLED && toGo(at) == 0) dark(this::arena);
                stays(waited, at);
            }
            case ARENA -> { if (beat == Stage.ARENA.to() + 4) eyes = new Eyes(stage, player); }
            case BATTLE -> {
                player.clear();
                here(player.getPosition());
                if (dim > 0) dim--;
                if (then == null && beat == LAST - Visitor.DUSK) dark(() -> film(Part.VICTORY));
                else if (then == null && beat < LAST - Visitor.DUSK && player.astray()) {
                    // Too close to the last blow to come back: it stays black until then.
                    if (beat > LAST - 2 * Visitor.DUSK - STILL - Visitor.LIFT) dark(() -> film(Part.VICTORY), LAST - beat); else dark(() -> player.back(_ -> true));
                }
            }
            case VICTORY -> { if (beat == Street.FEAST) enter(Part.PARTY); }
            case PARTY -> {
                if (beat == Street.LAKE - 10) player.horizon(Stage.END);
                if (beat == Stage.LENGTH - Stage.INTRO - 1 - Visitor.DUSK) dark(this::finish);
            }
            default -> {}
        }
        if (!more && part != Part.LEAVING) finish();
    }

    private void walk() {
        if (dim > 0) dim--; else ran++;
        player.clear();
        here(player.getPosition());
        if (then == null && player.astray()) dark(this::back);
    }

    /** Whether they get on, while somebody waits; from the moment that one came. */
    private void stays(boolean waited, Pos at) {
        if (!waited) { wanted = idle = 0; return; }
        wanted++;
        if (then != null || dim > 0) return;
        if (idle++ == 0 || at.distance(last) > 3) { last = at; idle = 1; }
        if (idle == REMIND) player.tell("Head to the city center to go on with your story.");
        if (idle >= GIVE_UP || wanted >= LONGEST) { givenUp = true; dark(this::finish); }
    }

    /** Where the player walks: no fire comes right before their eyes. */
    private void here(Pos at) { GpuParticles.walks(world, at); }
    private void gone() { GpuParticles.stands(world); }

    /** How far somebody still has to walk: along the street, however it bends, and from the arches on straight ahead. */
    static double toGo(Pos at) {
        double far = Math.hypot(at.x(), at.z());
        return far < ARCHES ? Math.max(0, far - NEAR) : Math.max(0, GATE - Street.progress(at)) + ARCHES - NEAR;
    }
    /** Back on the path, no further from the square than they had come; but the last steps to it they have to walk. */
    private void back() {
        double most = Math.max(4, toGo(player.path()) + 0.5);
        player.back(at -> part != Part.RUN || toGo(at) <= most && toGo(at) > 1);
    }

    private void enter(Part next) { part = next; Sounds.part(world, next); }

    private void dark(Runnable then) { dark(then, Visitor.DUSK); }
    private void dark(Runnable then, int soon) {
        player.black(Visitor.DUSK, soon - Visitor.DUSK + STILL);
        this.then = then;
        this.soon = soon;
        dim = soon + STILL + Visitor.LIFT;
    }

    private void watch() {
        gone();
        stage.filming(true);
        player.sit(SEAT);
        stage.camera().addViewer(player);
        ModelEngine.spectate(player, stage.camera());
    }

    /** The next slice. */
    private void film(Part next) { enter(next); watch(); }

    private void arena() {
        player.hideBossBar(bar);
        film(Part.ARENA);
        // Whoever runs is there before the film is, and would look at the street until it has caught up.
        stage.skipTo(WAIT);
        stage.resume();
    }

    /** The camera is at rest where a player's eyes would be: they are the player's own from now on. */
    private void control() {
        Pos eye = stage.camera().getPosition();
        player.walk(new Pos(eye.x(), City.height(eye.x(), eye.z()) + 1, eye.z(), eye.yaw(), eye.pitch()));
        eyes.close();
        eyes = null;
        stage.filming(false);
        stage.camera().removeViewer(player);
        if (part == Part.ARENA) { enter(Part.BATTLE); return; }
        enter(Part.WALK);
        ran = 0;
        stage.hold(PEACE);
    }
}
