package showcase;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.kyori.adventure.resource.ResourcePackInfo;
import net.kyori.adventure.resource.ResourcePackRequest;
import net.kyori.adventure.resource.ResourcePackStatus;
import net.kyori.adventure.text.Component;
import net.minestom.server.entity.Player;
import ca.atlasengine.multipart.pack.PlayerRenderSettings;
import ca.atlasengine.multipart.pack.ResourcePackBundle;
import ca.atlasengine.multipart.pack.ResourcePackBundle.PackEntry;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;

/** Offers every variant of the resource pack over HTTP and sends each player the one that fits their settings. */
public final class PackServer {
    private static final int PORT = Integer.getInteger("demo.packPort", 25567);
    /** Where players download it: {@code https://packs.example.com}. Without this, from {@link #PORT} at the address they joined. */
    private static final @Nullable String URL = System.getProperty("demo.packUrl");

    private final ResourcePackBundle bundle;
    private final Map<String, Path> files = new HashMap<>();

    public PackServer(ResourcePackBundle bundle) throws IOException {
        this.bundle = bundle;
        add(bundle.defaultPack());
        bundle.applePack().ifPresent(this::add);
        bundle.cpuPack().ifPresent(this::add);
        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);
        server.createContext("/", this::serve);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor()); // One slow download must not hold up the others.
        server.start();
    }

    private void add(PackEntry entry) { files.put("/" + entry.sha1() + ".zip", entry.file()); }

    private void serve(HttpExchange exchange) throws IOException {
        try (exchange) {
            Path file = files.get(exchange.getRequestURI().getPath());
            if (file == null) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            exchange.sendResponseHeaders(200, Files.size(file));
            Files.copy(file, exchange.getResponseBody());
        }
    }

    /** Sends {@code player} their pack and calls {@code onFinished} when the client has loaded or refused it. */
    public void send(Player player, PlayerRenderSettings settings, Runnable onFinished) {
        PackEntry chosen = bundle.resolve(settings);
        player.sendResourcePacks(ResourcePackRequest.resourcePackRequest()
                .packs(ResourcePackInfo.resourcePackInfo()
                        .uri(URI.create((URL != null ? URL : "http://" + host(player) + ":" + PORT) + "/" + chosen.sha1() + ".zip"))
                        .hash(chosen.sha1())
                        .build())
                .replace(true)
                .required(true)
                .prompt(Component.text("WSEE demo pack (" + chosen.profile().displayName() + ")"))
                .callback((_, status, _) -> {
                    if (status.intermediate()) return;
                    if (status != ResourcePackStatus.SUCCESSFULLY_LOADED) IO.println("A player did not load the resource pack: " + status);
                    Sounds.loaded(player);
                    onFinished.run();
                })
                .build());
    }

    /** The address the player joined with, so the pack comes from the same place under any name. */
    private static String host(Player player) {
        String joined = player.getPlayerConnection().getServerAddress();
        if (joined == null) return "localhost";
        joined = joined.split("\0", 2)[0]; // Some mod loaders append their name.
        if (joined.endsWith(".")) joined = joined.substring(0, joined.length() - 1);
        return joined.matches("[A-Za-z0-9.-]{1,253}") ? joined : "localhost";
    }
}
