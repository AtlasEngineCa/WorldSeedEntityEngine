import net.minestom.server.Auth;
import net.minestom.server.MinecraftServer;
import net.minestom.server.ServerFlag;
import net.minestom.server.ServerProcess;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.event.GlobalEventHandler;
import net.minestom.server.event.player.AsyncPlayerConfigurationEvent;
import net.minestom.server.instance.InstanceContainer;
import net.minestom.server.instance.LightingChunk;
import net.minestom.server.registry.RegistryKey;
import net.minestom.server.thread.TickSchedulerThread;
import net.minestom.server.world.DimensionType;
import ca.atlasengine.multipart.ModelEngine;
import ca.atlasengine.multipart.pack.PackChooser;
import ca.atlasengine.multipart.pack.PlayerSettingsStore;
import ca.atlasengine.multipart.pack.ResourcePackBundle;
import ca.atlasengine.multipart.pack.SqlitePlayerSettingsStore;
import showcase.Door;
import showcase.GpuPack;
import showcase.PackServer;
import showcase.Show;
import showcase.Stage;
import showcase.Visitor;

/**
 * The demo server. Every player plays the story of the gear city, then walks about in it with the others: see {@link Show}.
 * System properties for operators: {@code demo.port} (25565), {@code demo.packPort} (25567), {@code demo.packUrl} (the
 * address players download the pack from) and {@code demo.stories} (2, the stories that run at once).
 */
void main() throws Exception {
    MinecraftServer.init(new Auth.Online());

    IO.println("Building the resource packs");
    ResourcePackBundle bundle = GpuPack.load();

    // The city that all share, and a world for each story that can run at once.
    IO.println("Building the gear city");
    var dimension = Stage.dimension();
    InstanceContainer city = world(dimension);
    var stories = new ArrayList<InstanceContainer>();
    for (int i = 0; i < Math.max(1, Integer.getInteger("demo.stories", 2)); i++) stories.add(world(dimension));
    // Players spawn here for one tick on their way to one of those.
    InstanceContainer porch = MinecraftServer.getInstanceManager().createInstanceContainer(dimension);

    // The graphics pack each player picked.
    PlayerSettingsStore settings = new SqlitePlayerSettingsStore(Path.of("build/demo-player-settings.db"));
    ModelEngine.setSettingsStore(porch, settings);
    ModelEngine.setSettingsStore(city, settings);
    for (var story : stories) ModelEngine.setSettingsStore(story, settings);
    Runtime.getRuntime().addShutdownHook(new Thread(settings::close));

    GlobalEventHandler events = MinecraftServer.getGlobalEventHandler();
    new Door(events);
    PackServer packs = new PackServer(bundle);
    MinecraftServer.getConnectionManager().setPlayerProvider(Visitor::new);
    IO.println("Spawning the models");
    Show show = new Show(city, stories);

    // Players see black until they have picked a graphics pack and loaded it, on every join.
    events.addListener(AsyncPlayerConfigurationEvent.class, event -> settings.delete(event.getPlayer().getUuid()));
    PackChooser.BlackScreenGate gate = PackChooser.blackScreenGate(events, porch, new Pos(0.5, 64, 0.5), packs::send, show::enter, bundle.hasAppleVariant());
    MinecraftServer.getCommandManager().setUnknownCommandCallback((sender, _) -> sender.sendMessage("Command not found."));
    MinecraftServer.getCommandManager().register(gate.command());
    MinecraftServer.getCommandManager().register(show.commands());

    int port = Integer.getInteger("demo.port", 25565);
    IO.println("Running the first " + WARM_UP + " ticks");
    open(port);
    IO.println("The demo is running. Join localhost" + (port == 25565 ? "" : ":" + port) + " with Minecraft 26.4.1.");
}

private static final int WARM_UP = 300;

/** What {@link MinecraftServer#start} does, after {@link #WARM_UP} ticks without a pause: the first ticks after a start are slow. */
static void open(int port) {
    ServerProcess process = MinecraftServer.process();
    process.dispatcher().start();
    for (int tick = 0; tick < WARM_UP; tick++) process.ticker().tick(System.nanoTime());
    process.start(new InetSocketAddress("0.0.0.0", port));
    new TickSchedulerThread(process).start();
}

/** The gear city, with every chunk a player can see loaded and lit: lighting a chunk later would stall the server. */
static InstanceContainer world(RegistryKey<DimensionType> dimension) {
    InstanceContainer world = MinecraftServer.getInstanceManager().createInstanceContainer(dimension);
    world.setChunkSupplier(LightingChunk::new);
    world.setGenerator(Stage.terrain());
    world.setTime(0);
    world.defaultClock().pause();
    int radius = 190 / 16 + ServerFlag.CHUNK_VIEW_DISTANCE + 1;
    var loading = new ArrayList<CompletableFuture<?>>();
    for (int x = -radius; x <= radius; x++) for (int z = -radius; z <= radius; z++) loading.add(world.loadChunk(x, z));
    loading.forEach(CompletableFuture::join);
    LightingChunk.relight(world, world.getChunks());
    return world;
}
