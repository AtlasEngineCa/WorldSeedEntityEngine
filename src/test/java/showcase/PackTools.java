package showcase;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;

/** What {@code tools/build_gpu_pack.py} needs: Python with its packages, and Minecraft's shaders. The Gradle plugin's GpuPackTask does the same. */
final class PackTools {
    private static final String VERSION = "26.4.1", MANIFEST = "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json";
    private static final Path VENV = Path.of("build/demo-python"), SHADERS = Path.of("tools/vanilla-26.4"), JAR = Path.of("build/minecraft-" + VERSION + ".jar");
    private static final boolean WINDOWS = System.getProperty("os.name").toLowerCase().contains("win");

    private PackTools() {}

    /** A Python with numpy, scipy and pillow: the installed one, or a virtual environment in {@code build}. */
    static String python() throws IOException, InterruptedException {
        String installed = null;
        for (String name : List.of("python3", "python"))
            if (installed == null && works(name, "import sys; sys.exit(sys.version_info < (3, 9))")) installed = name;
        if (installed == null) throw new IOException("Python 3.9 or newer is not installed");
        String packages = "import numpy, scipy, PIL", virtual = VENV.resolve(WINDOWS ? "Scripts/python.exe" : "bin/python").toString();
        if (works(installed, packages)) return installed;
        if (works(virtual, packages)) return virtual;
        IO.println("Installing numpy, scipy and pillow into " + VENV);
        run(List.of(installed, "-m", "venv", VENV.toString()));
        run(List.of(virtual, "-m", "pip", "install", "--quiet", "--disable-pip-version-check", "-r", "tools/requirements.txt"));
        return virtual;
    }

    /** Extracts Minecraft's shaders from the launcher's client, or from one downloaded from Mojang. */
    static void shaders(String python) throws IOException, InterruptedException {
        if (Files.isRegularFile(SHADERS.resolve("assets/minecraft/shaders/core/entity.vsh"))) return;
        run(List.of(python, "tools/extract_vanilla_shaders.py", "--jar", client().toString()));
    }

    private static Path client() throws IOException, InterruptedException {
        String home = System.getProperty("user.home"), data = System.getenv().getOrDefault("APPDATA", home), jar = "versions/" + VERSION + "/" + VERSION + ".jar";
        for (Path found : List.of(Path.of(home, ".minecraft", jar), Path.of(home, "Library/Application Support/minecraft", jar), Path.of(data, ".minecraft", jar),
                Path.of(home, ".gradle/caches/wsee/minecraft", VERSION + ".jar"), JAR))
            if (Files.isRegularFile(found)) return found;
        IO.println("Downloading the Minecraft " + VERSION + " client from Mojang for its shaders");
        try (HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build()) {
            for (var version : json(http, MANIFEST).getAsJsonArray("versions")) {
                if (!version.getAsJsonObject().get("id").getAsString().equals(VERSION)) continue;
                JsonObject client = json(http, version.getAsJsonObject().get("url").getAsString()).getAsJsonObject("downloads").getAsJsonObject("client");
                byte[] bytes = get(http, client.get("url").getAsString());
                String sha1 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(bytes));
                if (!sha1.equals(client.get("sha1").getAsString())) throw new IOException("The downloaded Minecraft client has the wrong SHA-1: " + sha1);
                Files.createDirectories(JAR.getParent());
                return Files.write(JAR, bytes);
            }
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        throw new IOException("Mojang does not list Minecraft " + VERSION);
    }

    private static JsonObject json(HttpClient http, String url) throws IOException, InterruptedException {
        return JsonParser.parseString(new String(get(http, url))).getAsJsonObject();
    }

    private static byte[] get(HttpClient http, String url) throws IOException, InterruptedException {
        var response = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMinutes(5)).build(), HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200) throw new IOException(url + " answered " + response.statusCode());
        return response.body();
    }

    private static boolean works(String python, String script) throws InterruptedException {
        try {
            return new ProcessBuilder(python, "-c", script).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor() == 0;
        } catch (IOException e) {
            return false;
        }
    }

    static void run(List<String> command) throws IOException, InterruptedException {
        int exit = new ProcessBuilder(command).inheritIO().start().waitFor();
        if (exit != 0) throw new IOException(String.join(" ", command.subList(0, Math.min(4, command.size()))) + " ended with code " + exit);
    }
}
