import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.minestom.server.Auth;
import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.entity.Entity;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.GameMode;
import net.minestom.server.entity.Player;
import net.minestom.server.event.player.AsyncPlayerConfigurationEvent;
import net.minestom.server.event.player.PlayerPacketOutEvent;
import net.minestom.server.event.server.ServerTickMonitorEvent;
import net.minestom.server.instance.InstanceContainer;
import net.minestom.server.instance.LightingChunk;
import net.minestom.server.instance.block.Block;
import ca.atlasengine.multipart.GenericModel;
import ca.atlasengine.multipart.ModelEngine;
import ca.atlasengine.multipart.RenderMode;
import ca.atlasengine.multipart.animations.AnimationHandler;
import ca.atlasengine.multipart.animations.AnimationHandlerImpl;
import ca.atlasengine.multipart.model_bones.display_entity.ModelBonePartDisplay;
import ca.atlasengine.multipart.pack.PackChooser;
import showcase.BenchmarkPack;
import showcase.PackServer;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.atomic.LongAdder;

/**
 * Shows the one player who joins 100 to 2,000 walking models in each render mode and adds a line for each to
 * {@code build/benchmark.csv}. Run it with {@code ./gradlew benchmark}.
 */
private static final Path FILE = Path.of("build/benchmark.csv");
private static final String COLUMNS = "time,scene,mode,models,bones,entities,ticks/s,tick ms average,tick ms 95%,packets/s,KB/s,seconds measured\n";
private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
private static final List<String> MODELS = List.of("gem_golem.bbmodel", "boneguard.bbmodel", "tinguard.bbmodel");
private static final int[] SCENES = {100, 300, 1000, 2000};
private static final int SETTLE = 8, MEASURE = 10;
/** How many models appear in a tick. */
private static final int EACH = 50;
private static final Pos SEAT = new Pos(0.5, 53, 0.5, 0, 28);

private enum Mode {
    SHADER("tier 1 (shader-compiled)"), MAP("tier 2 (map texture)"), CPU("CPU");
    final String title;
    Mode(String title) { this.title = title; }
}

private static final LongAdder PACKETS = new LongAdder(), BYTES = new LongAdder();
private static final List<Double> TICKS = Collections.synchronizedList(new ArrayList<>());
private static InstanceContainer world;
private static volatile boolean running;

void main() throws Exception {
    MinecraftServer server = MinecraftServer.init(new Auth.Online());
    IO.println("Building the resource packs");
    var bundle = BenchmarkPack.load(MODELS, SCENES[SCENES.length - 1] / MODELS.size() + 1);

    world = MinecraftServer.getInstanceManager().createInstanceContainer();
    world.setChunkSupplier(LightingChunk::new);
    world.setGenerator(unit -> unit.modifier().fillHeight(0, 40, Block.SMOOTH_STONE));
    world.setTime(6000);
    world.defaultClock().pause();

    var events = MinecraftServer.getGlobalEventHandler();
    var playing = new AtomicReference<Player>();
    events.addListener(AsyncPlayerConfigurationEvent.class, event -> {
        Player now = playing.get();
        if (running || now != null && now.isOnline()) event.getPlayer().kick(Component.text("The benchmark is running for another player."));
        else playing.set(event.getPlayer());
    });
    events.addListener(PlayerPacketOutEvent.class, _ -> PACKETS.increment());
    events.addListener(ServerTickMonitorEvent.class, event -> TICKS.add(event.getTickMonitor().getTickTime()));
    PackChooser.blackScreenGate(events, world, SEAT, new PackServer(bundle)::send, player -> Thread.ofVirtual().start(() -> run(player)), bundle.hasAppleVariant());

    int port = Integer.getInteger("demo.port", 25565);
    server.start(new InetSocketAddress("127.0.0.1", port + 1));
    relay(port, port + 1);
    IO.println("The benchmark is running. Join localhost" + (port == 25565 ? "" : ":" + port) + " with Minecraft 26.4.1.");
}

/** Every scene in every mode, one after the other. */
static void run(Player player) {
    running = true;
    var camera = new Entity(EntityType.ITEM_DISPLAY);
    var bar = BossBar.bossBar(Component.empty(), 0, BossBar.Color.WHITE, BossBar.Overlay.PROGRESS);
    tick(() -> {
        player.setGameMode(GameMode.SPECTATOR);
        camera.setNoGravity(true);
        camera.setInstance(world, SEAT).join();
        ModelEngine.spectate(player, camera);
        player.showBossBar(bar);
    });
    // Whoever picked CPU mode has a pack without shaders.
    var modes = ModelEngine.getPlayerSettings(player).gpuEnabled() ? Mode.values() : new Mode[]{Mode.CPU};
    int done = 0;
    try {
        if (!Files.exists(FILE)) Files.writeString(FILE, COLUMNS);
        for (int models : SCENES) for (Mode mode : modes) {
            bar.name(Component.text(String.format("%,d models, %s", models, mode.title)));
            bar.progress(done++ / (float) (SCENES.length * modes.length));
            String line = measure(player, camera, models, mode);
            if (!player.isOnline()) return;
            Files.writeString(FILE, line, StandardOpenOption.APPEND);
        }
        bar.name(Component.text("Done"));
        bar.progress(1);
        String where = "The results are in " + FILE.toAbsolutePath();
        player.sendMessage(Component.text(where));
        IO.println(where);
    } catch (IOException e) {
        throw new UncheckedIOException(e);
    } finally {
        tick(camera::remove);
        running = false;
    }
}

/** Spawns the models, waits for the client to settle, measures, and removes them. Returns the line for the spreadsheet. */
static String measure(Player player, Entity camera, int models, Mode mode) {
    record Walker(GenericModel model, AnimationHandler animations) {}
    var crowd = new ArrayList<Walker>();
    var places = places(models).iterator();
    while (places.hasNext()) tick(() -> {
        for (int i = 0; i < EACH && places.hasNext(); i++) {
            String name = MODELS.get(crowd.size() % MODELS.size());
            GenericModel model = GenericModel.of(mode == Mode.MAP ? BenchmarkPack.MAP + name : name);
            model.setRenderMode(mode == Mode.CPU ? RenderMode.CPU : RenderMode.GPU_ONLY);
            model.init(world, places.next());
            model.addViewer(player);
            var animations = new AnimationHandlerImpl(model);
            animations.playRepeat("walk");
            crowd.add(new Walker(model, animations));
        }
    });
    sleep(SETTLE);

    TICKS.clear();
    PACKETS.reset();
    BYTES.reset();
    long start = System.nanoTime();
    sleep(MEASURE);
    double seconds = (System.nanoTime() - start) / 1e9;
    long packets = PACKETS.sum(), bytes = BYTES.sum();
    var ticks = TICKS.stream().sorted().toList();

    long bones = crowd.stream().flatMap(walker -> walker.model().getParts().stream()).filter(ModelBonePartDisplay.class::isInstance).count();
    long entities = world.getEntities().stream().filter(entity -> entity != camera && entity.isViewer(player)).count();
    for (int i = 0; i < crowd.size(); i += EACH) {
        var some = crowd.subList(i, Math.min(crowd.size(), i + EACH));
        tick(() -> some.forEach(walker -> { walker.animations().destroy(); walker.model().destroy(); }));
    }
    sleep(1);
    return String.format(Locale.ROOT, "%s,%d models,%s,%d,%d,%d,%.1f,%.2f,%.2f,%.0f,%.0f,%.1f%n", LocalDateTime.now().format(TIME), models, mode.title,
            models, bones, entities, ticks.size() / seconds, ticks.stream().mapToDouble(ms -> ms).average().orElse(0), ticks.get(ticks.size() * 95 / 100),
            packets / seconds, bytes / 1000.0 / seconds, seconds);
}

/** Rows in front of the camera that get wider with the distance, so that every model is in the picture. */
static List<Pos> places(int count) {
    var places = new ArrayList<Pos>();
    for (int row = 0; places.size() < count; row++) {
        int z = 9 + 2 * row, wide = z - 2;
        for (int i = 0; i < wide && places.size() < count; i++) places.add(new Pos(2 * i - wide + 1.5, 40, z, 180, 0));
    }
    return places;
}

/** Runs {@code work} in the next tick and waits for it. */
static void tick(Runnable work) {
    var done = new CompletableFuture<Void>();
    MinecraftServer.getSchedulerManager().scheduleNextTick(() -> {
        try { work.run(); done.complete(null); } catch (Throwable e) { done.completeExceptionally(e); }
    });
    done.join();
}

static void sleep(int seconds) {
    try { Thread.sleep(seconds * 1000L); } catch (InterruptedException e) { throw new IllegalStateException(e); }
}

/** Players join {@code port}. It passes everything on to the server at {@code inside} and counts the bytes that come back, compressed as they are. */
static void relay(int port, int inside) throws IOException {
    var server = new ServerSocket(port);
    Thread.ofPlatform().start(() -> {
        while (true) try {
            Socket player = server.accept(), game = new Socket("127.0.0.1", inside);
            for (Socket socket : List.of(player, game)) socket.setTcpNoDelay(true);
            Thread.ofPlatform().daemon().start(() -> pass(player, game, new LongAdder()));
            Thread.ofPlatform().daemon().start(() -> pass(game, player, BYTES));
        } catch (IOException e) {
            IO.println("A connection failed: " + e.getMessage());
        }
    });
}

private static void pass(Socket from, Socket to, LongAdder count) {
    try (from; to) {
        byte[] buffer = new byte[1 << 18];
        for (int read; (read = from.getInputStream().read(buffer)) >= 0; count.add(read)) to.getOutputStream().write(buffer, 0, read);
    } catch (IOException closed) {
        // The player has left.
    }
}
