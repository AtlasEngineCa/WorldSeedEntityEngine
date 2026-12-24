package showcase;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.ShadowColor;
import net.kyori.adventure.text.format.TextColor;
import ca.atlasengine.multipart.ModelEngine;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * At the top left of the screen: the city is defended, how many of its {@link Anecdotes} the player has collected, and a gear for
 * each. The whole look is here: the letters and gears, the colors, the rows, and the edge they are at.
 *
 * <p>It is the title of a boss bar whose own sprites are transparent. The client centers that title. It is written {@link #FAR} to
 * the right of the center, where no screen reaches, and the text shader puts what it finds there at an edge of it: see
 * {@link #shader}. A pack without shaders gets the same panel at the top center. The client's toasts come in at the top right.
 */
final class Panel {
    /** The color of boss bar that has no sprites here. The story's is red. */
    private static final BossBar.Color UNSEEN = BossBar.Color.WHITE;
    private static final TextColor GOLD = NamedTextColor.GOLD, WHITE = NamedTextColor.WHITE, GREEN = TextColor.color(85, 235, 85);
    /** The dark edge round everything. */
    private static final int INK = 0xff261c14;

    /** The edge of the screen: 0 for the left one, 1 for the right one. */
    private static final int EDGE = 0;
    /** In pixels of the interface: how far to the right, how far from the edge of the screen, how wide, and between two words. */
    private static final int FAR = 1 << 14, MARGIN = 6, WIDE = 102, GAP = 4;
    /** The top of each row on the screen: two of letters, two of gears. The title of the first boss bar is at 3. */
    private static final int[] TOPS = {6, 18, 31, 44};
    private static final int TITLE = 3, IN_ROW = 8;

    /** The letters it needs, 9 rows high, two of them below the line. */
    private static final String LETTERS = "DACefndthiycos0123456789[]/\u2714";
    private static final String ROWS = """
            ####. .###. .###. ..... ..## ..... ....# .#. #.... # ..... ..... ..... ..... .###. ..#.. .###. .###. ...#. ##### ..##. ##### .###. .###. ### ### ....# ........
            #...# #...# #...# ..... .#.. ..... ....# .#. #.... . ..... ..... ..... ..... #...# .##.. #...# #...# ..##. #.... .#... ....# #...# #...# #.. ..# ...#. .......#
            #...# #...# #.... .###. #### #.##. .##.# ### #.##. # #...# .###. .###. .#### #..## ..#.. ....# ....# .#.#. ####. #.... ...#. #...# #...# #.. ..# ...#. ......##
            #...# ##### #.... #...# .#.. ##..# #..## .#. ##..# # #...# #...# #...# #.... #.#.# ..#.. ..##. ..##. #..#. ....# ####. ...#. .###. .#### #.. ..# ..#.. #....##.
            #...# #...# #.... ##### .#.. #...# #...# .#. #...# # #...# #.... #...# .###. ##..# ..#.. .#... ....# ##### ....# #...# ..#.. #...# ....# #.. ..# .#... ##..##..
            #...# #...# #...# #.... .#.. #...# #...# .#. #...# # #...# #...# #...# ....# #...# ..#.. #.... #...# ...#. #...# #...# ..#.. #...# ...#. #.. ..# .#... .####...
            ####. #...# .###. .#### .#.. #...# .#### ..# #...# # .#### .###. .###. ####. .###. ##### ##### .###. ...#. .###. .###. ..#.. .###. .##.. ### ### #.... ..##....
            ..... ..... ..... ..... .... ..... ..... ... ..... . ....# ..... ..... ..... ..... ..... ..... ..... ..... ..... ..... ..... ..... ..... ... ... ..... ........
            ..... ..... ..... ..... .... ..... ..... ... ..... . ####. ..... ..... ..... ..... ..... ..... ..... ..... ..... ..... ..... ..... ..... ... ... ..... ........
            """;
    private static final String[][] SHAPES = ROWS.lines().map(row -> row.split(" ")).toArray(String[][]::new);

    /**
     * The bars of a film: the title of another boss bar, one black glyph for the top of the screen and one for the bottom. The shader
     * stretches them. As high as a picture of 2.35 : 1 leaves free on a screen of 16 : 9. Without shaders there are none.
     */
    static final BossBar BARS = BossBar.bossBar(Component.text("\ue200\ue201\ue202\ue201\ue203").font(Key.key("wsee", "bars")).shadowColor(ShadowColor.none()), 0, UNSEEN, BossBar.Overlay.PROGRESS);
    private static final int BARS_AT = 1 << 16, BAR = 8, BAR_GAP = 64;
    private static final double BAR_HIGH = 0.12;

    /** What a gear says: an anecdote that is missing, collected, or collected a moment ago. */
    enum Gear {
        DARK(0xff5c5046, 0xff3c322c, 0), BRASS(0xffd69a3a, 0xff8c5820, 0xfffad678), CREAM(0xfffff0cd, 0xfffad678, 0);
        /** Its color, that of its lower right part, and of the light on its upper left one, if there is any. */
        final int color, shade, light;
        Gear(int color, int shade, int light) { this.color = color; this.shade = shade; this.light = light; }
    }
    private static final String[] GEAR = {"....###....", ".##.###.##.", ".#########.", "..#######..", "####...####", "####...####", "####...####", "..#######..", ".#########.", ".##.###.##.", "....###...."};
    private static final int[][] LIGHT = {{4, 0}, {5, 0}, {1, 1}, {2, 1}, {1, 2}, {4, 1}, {2, 3}, {0, 4}, {1, 4}, {0, 5}};
    /** For so many ticks a gear is cream. */
    private static final int FRESH = 30;

    /** The first gear, and glyphs without a picture that move what follows: by 1, 2, 4 and so on to the right, and to the left. */
    private static final char GEARS = '\ue140', RIGHT = '\ue100', LEFT = '\ue120';

    /** Whether the pack for the GPU could be built. Without it there is nothing that moves the panel. */
    static boolean moves;

    /** How many are collected, and how many of those a moment ago. */
    record State(int all, int collected, int fresh) {
        /** They fill in order, whichever anecdote it is. */
        Gear gear(int i) { return i < collected - fresh ? Gear.BRASS : i < collected ? Gear.CREAM : Gear.DARK; }
    }

    private final BossBar bar = BossBar.bossBar(Component.empty(), 0, UNSEEN, BossBar.Overlay.PROGRESS);
    private final Visitor player;
    /** What the client has; null while it has nothing. */
    private State state;
    private boolean moved;
    private int left;

    Panel(Visitor player) { this.player = player; }

    void show(int all, int collected) {
        moved = moved();
        write(new State(all, collected, 0));
        player.showBossBar(bar);
    }
    void hide() {
        if (state != null) player.hideBossBar(bar);
        state = null;
    }
    boolean shown() { return state != null; }

    /** One more is collected. */
    void collected() {
        left = FRESH;
        write(new State(state.all, state.collected + 1, state.fresh + 1));
    }
    /** Every tick. */
    void tick() { if (state != null && left > 0 && --left == 0) write(new State(state.all, state.collected, 0)); }

    /** They may have chosen another pack, which is loaded where they are: it is written for that one then. */
    void pack() {
        if (state == null || moved == moved()) return;
        moved = !moved;
        bar.name(text(state, moved));
    }
    private boolean moved() { return moves && ModelEngine.getPlayerSettings(player).gpuEnabled(); }

    /** Sends the title, if it is another one. */
    private void write(State next) {
        if (next.equals(state)) return;
        state = next;
        bar.name(text(next, moved));
    }

    /** All of it. For the client it is 0 wide, so that it begins in the very center. */
    static Component text(State state, boolean moved) {
        var out = Component.text().shadowColor(ShadowColor.none());
        int from = !moved ? -WIDE / 2 : EDGE == 0 ? FAR + MARGIN : FAR - MARGIN - WIDE;
        int at = letters(out, 0, from, "Defend the City ", GOLD, "\u2714", GREEN);
        at = letters(out, 1, -at, "Anecdotes [", GOLD, "" + state.collected, WHITE, "/", GOLD, "" + state.all, WHITE, "]", GOLD, state.collected < state.all ? "" : " \u2714", GREEN);
        for (int row = 2; row < TOPS.length; row++) {
            var gears = new StringBuilder(move(-at));
            at = 0;
            for (int i = (row - 2) * IN_ROW; i < Math.min(state.all, (row - 1) * IN_ROW); i++, at += GEAR.length + 2) gears.append((char) (GEARS + state.gear(i).ordinal())).append(move(-1));
            out.append(Component.text(gears.toString()).font(font(row)));
        }
        return out.append(Component.text(move(-from - at)).font(font(0))).build();
    }

    /** A row of text: {@code move} further on, then {@code parts}, text and its color in turn. Returns how wide it is. */
    private static int letters(TextComponent.Builder out, int row, int move, Object... parts) {
        int width = 0;
        var before = new StringBuilder(move(move));
        for (int i = 0; i < parts.length; i += 2) {
            var letters = new StringBuilder(before);
            before.setLength(0);
            for (char c : ((String) parts[i]).toCharArray()) {
                // A letter has a dark edge all round it, which lies over the one of the letter before.
                letters.append(c == ' ' ? move(GAP) : c + move(-2));
                width += c == ' ' ? GAP : SHAPES[0][LETTERS.indexOf(c)].length() + 1;
            }
            if (!letters.isEmpty()) out.append(Component.text(letters.toString(), (TextColor) parts[i + 1]).font(font(row)));
        }
        return width;
    }

    private static Key font(int row) { return Key.key("wsee", "panel" + row); }
    private static String move(int by) {
        var moves = new StringBuilder();
        for (int i = 0; 1 << i <= Math.abs(by); i++) if ((Math.abs(by) >> i & 1) != 0) moves.append((char) ((by > 0 ? RIGHT : LEFT) + i));
        return moves.toString();
    }

    /** Puts its letters and gears into a pack, one font for each row, and hides the boss bar they belong to. */
    static void font(Path pack) throws IOException {
        var letters = new BufferedImage(10 * LETTERS.length(), SHAPES.length + 2, BufferedImage.TYPE_INT_ARGB);
        for (int i = 0; i < LETTERS.length(); i++) {
            int one = i;
            draw(letters, i * 10, java.util.Arrays.stream(SHAPES).map(row -> row[one]).toArray(String[]::new), (_, _) -> 0xffffffff);
        }
        int size = GEAR.length + 2;
        var gears = new BufferedImage(size * Gear.values().length, size, BufferedImage.TYPE_INT_ARGB);
        for (Gear gear : Gear.values()) {
            draw(gears, gear.ordinal() * size, GEAR, (x, y) -> x + y >= 13 ? gear.shade : gear.color);
            if (gear.light != 0) for (int[] at : LIGHT) gears.setRGB(gear.ordinal() * size + 1 + at[0], 1 + at[1], gear.light);
        }
        GpuPack.image(letters, pack.resolve("assets/wsee/textures/font/panel.png"));
        GpuPack.image(gears, pack.resolve("assets/wsee/textures/font/gears.png"));
        var moves = new StringBuilder();
        for (int i = 0; 1 << i <= 2 * FAR; i++) moves.append(i == 0 ? "" : ", ").append("\"%c\": %d, \"%c\": %d".formatted(RIGHT + i, 1 << i, LEFT + i, -(1 << i)));
        for (int row = 0; row < TOPS.length; row++) {
            boolean text = row < 2;
            Path font = pack.resolve("assets/wsee/font/panel" + row + ".json");
            Files.createDirectories(font.getParent());
            Files.writeString(font, """
                    {"providers": [{"type": "space", "advances": {%s}},
                      {"type": "bitmap", "file": "wsee:font/%s.png", "height": %d, "ascent": %d, "chars": ["%s"]}]}
                    """.formatted(moves, text ? "panel" : "gears", text ? letters.getHeight() : size, TITLE + 7 - (TOPS[row] - 1),
                    text ? LETTERS : new String(new char[]{GEARS, GEARS + 1, GEARS + 2})));
        }
        Files.writeString(pack.resolve("assets/wsee/font/bars.json"), """
                {"providers": [{"type": "space", "advances": {"\\ue200": %d, "\\ue202": %d, "\\ue203": %d}},
                  {"type": "bitmap", "file": "wsee:font/black.png", "height": %d, "ascent": 7, "chars": ["\\ue201"]}]}
                """.formatted(BARS_AT, BAR_GAP - BAR - 1, -BARS_AT - BAR_GAP - BAR - 1, BAR));
        var nothing = new BufferedImage(182, 5, BufferedImage.TYPE_INT_ARGB);
        for (String part : new String[]{"background", "progress"})
            GpuPack.image(nothing, pack.resolve("assets/minecraft/textures/gui/sprites/boss_bar/" + UNSEEN.name().toLowerCase(java.util.Locale.ROOT) + "_" + part + ".png"));
    }

    private interface Paint { int at(int x, int y); }
    /** A shape with a dark edge all round it. */
    private static void draw(BufferedImage image, int left, String[] shape, Paint paint) {
        for (int y = 0; y < shape.length; y++) for (int x = 0; x < shape[y].length(); x++)
            if (shape[y].charAt(x) == '#') for (int dx = 0; dx <= 2; dx++) for (int dy = 0; dy <= 2; dy++) image.setRGB(left + x + dx, y + dy, INK);
        for (int y = 0; y < shape.length; y++) for (int x = 0; x < shape[y].length(); x++)
            if (shape[y].charAt(x) == '#') image.setRGB(left + x + 1, y + 1, paint.at(x, y));
    }

    /**
     * Adds the move to the effects' piece of the text shader, which the pack builder puts at the end of its {@code main}. Text of the
     * interface that begins {@link #FAR} to the right of the center comes to the edge. Nothing else is written so far out.
     */
    static void shader(Path pack) throws IOException {
        Files.writeString(pack.resolve("assets/wsee/gpu_particles/vertex_main.glsl"), """

                #ifndef AFFECTED_BY_FOG_AND_LIGHT
                    if(Position.x>%d.0){ // the bars of a film
                        float wide=2.0/ProjMat[0][0],high=2.0/abs(ProjMat[1][1]);
                        float at=Position.x-%d.0-floor(ceil(wide-0.01)*0.5);
                        bool low=mod(Position.y-%d.0,19.0)>4.0;
                        float thick=high*%s;
                        vec2 to=vec2(mod(at+16.0,%d.0)>20.0?wide+1.0:-1.0,at>32.0?(low?high+1.0:high-thick):(low?thick:-1.0));
                        gl_Position=ProjMat*ModelViewMat*vec4(to,Position.z,1.0);
                    }
                    else if(Position.x>%d.0){ // the panel: see showcase/Panel.java
                        float wide=2.0/ProjMat[0][0];
                        gl_Position=ProjMat*ModelViewMat*vec4(Position.x-%d.0-floor(ceil(wide-0.01)*0.5)+wide*%d.0,Position.yz,1.0);
                    }
                #endif
                """.formatted(BARS_AT / 2, BARS_AT, TITLE, BAR_HIGH, BAR_GAP, FAR / 2, FAR, EDGE), StandardOpenOption.APPEND);
    }
}
