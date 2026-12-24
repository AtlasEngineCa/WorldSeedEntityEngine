package ca.atlasengine.gradle;

import groovy.json.JsonSlurper;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.MapProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputDirectory;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;
import org.gradle.work.DisableCachingByDefault;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Builds the GPU resource pack with the Python pack builder bundled in the plugin.
 * <p>
 * The tools, their Python environment and the vanilla shaders they patch are set up once per
 * plugin version under {@code <Gradle user home>/caches/wsee}.
 */
@DisableCachingByDefault(because = "Depends on a local Python environment")
public abstract class GpuPackTask extends DefaultTask {
    private static final String MANIFEST = "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json";
    private static final String PROBE = "import numpy, scipy, PIL";

    /** The {@code wseeCompileModels} output. */
    @InputDirectory
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract DirectoryProperty getAssets();

    /** Model IDs to render on the GPU. */
    @Input
    public abstract ListProperty<String> getGpuModels();

    /** Model IDs shipped for {@code RenderMode.CPU} only. */
    @Input
    public abstract ListProperty<String> getCpuModels();

    /** Simultaneous GPU instances per model type. */
    @Input
    public abstract Property<Integer> getChannels();

    /** GPU models compiled into the shaders; see {@link WSEEModel#shader()}. */
    @Input
    public abstract ListProperty<String> getShaderModels();

    /** Per-model GPU instance limits; see {@link WSEEModel#getMaxInstances()}. */
    @Input
    public abstract MapProperty<String, Integer> getMaxInstances();

    /** Compiled model scale. */
    @Input
    public abstract Property<Double> getScale();

    /** Python 3 executable. */
    @Input
    public abstract Property<String> getPython();

    /** Minecraft client jar to extract the vanilla shaders from. */
    @Optional
    @InputFile
    @PathSensitive(PathSensitivity.NONE)
    public abstract RegularFileProperty getClientJar();

    /** Whether Gradle runs with {@code --offline}. */
    @Internal
    public abstract Property<Boolean> getOffline();

    /** Shared cache directory for the tools, Python environment and client jar. */
    @Internal
    public abstract DirectoryProperty getCache();

    /** Receives {@code resource-pack.zip}, {@code render-pack.json} and {@code assets/}. */
    @OutputDirectory
    public abstract DirectoryProperty getPack();

    /** The plugin version, so a plugin update rebuilds the pack. */
    @Input
    public String getToolsVersion() {
        return WSEEPlugin.version();
    }

    @TaskAction
    void build() throws IOException, InterruptedException {
        Path assets = getAssets().get().getAsFile().toPath();
        List<String> cpuModels = getCpuModels().get();
        List<String> gpuModels = getGpuModels().get();
        List<String> compiled = compiledModels(assets);
        if (gpuModels.isEmpty())
            throw new GradleException("wseeGpuPack found no models to render on the GPU in " + assets.resolve("models"));
        for (String model : Stream.concat(gpuModels.stream(), cpuModels.stream()).toList())
            if (!compiled.contains(model))
                throw new GradleException("Model '" + model + "' is not in the models directory. Available: "
                        + String.join(", ", compiled));

        List<String> shaderModels = getShaderModels().get();
        Map<String, Integer> maxInstances = new java.util.TreeMap<>(getMaxInstances().get());
        for (String model : Stream.concat(shaderModels.stream(), maxInstances.keySet().stream()).toList())
            if (!gpuModels.contains(model))
                throw new GradleException("Model '" + model + "' has maxInstances but is not a GPU model. GPU models: "
                        + String.join(", ", gpuModels));

        Path home = getCache().get().getAsFile().toPath().resolve(WSEEPlugin.version());
        Path tools = unpackTools(home);
        String python = python(home, tools);
        extractShaders(python, tools);

        List<String> command = new ArrayList<>(List.of(python, tools.resolve("build_gpu_pack.py").toString(),
                "--assets", assets.toString(), "--out", getPack().get().getAsFile().getAbsolutePath(),
                "--channels", getChannels().get().toString(), "--scale", getScale().get().toString()));
        for (String model : shaderModels) command.addAll(List.of("--shader-model", model));
        maxInstances.forEach((model, count) -> command.addAll(List.of("--max-instances", model + "=" + count)));
        for (String model : gpuModels) command.addAll(List.of("--model", model));
        for (String model : cpuModels) command.addAll(List.of("--cpu-model", model));
        run("The GPU pack build", command, true);
    }

    /** Model IDs under {@code assets/models}: every directory that holds a {@code model.geo.json}. */
    private static List<String> compiledModels(Path assets) throws IOException {
        Path models = assets.resolve("models");
        if (!Files.isDirectory(models)) return List.of();
        try (Stream<Path> files = Files.walk(models)) {
            return files.filter(path -> path.getFileName().toString().equals("model.geo.json"))
                    .map(path -> models.relativize(path.getParent()).toString().replace('\\', '/')).sorted().toList();
        }
    }

    /** Unpacks the bundled Python tools once. Returns {@code <home>/tools}. */
    private Path unpackTools(Path home) throws IOException {
        Path tools = home.resolve("tools"), marker = tools.resolve(".complete");
        byte[] bundled;
        try (InputStream stream = GpuPackTask.class.getResourceAsStream("wsee-tools.zip")) {
            if (stream == null) throw new GradleException("wsee-tools.zip is missing from the plugin jar");
            bundled = stream.readAllBytes();
        }
        // The marker holds the hash of the tools it was unpacked from, so a rebuilt plugin of the
        // same version (a snapshot, a local build) never runs an older copy.
        String hash;
        try {
            hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(bundled));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        if (Files.exists(marker) && Files.readString(marker).trim().equals(hash)) return tools;
        Files.createDirectories(tools);
        Files.deleteIfExists(marker);
        {
            try (ZipInputStream zip = new ZipInputStream(new java.io.ByteArrayInputStream(bundled))) {
                for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                    Path target = tools.resolve(entry.getName()).normalize();
                    if (!target.startsWith(tools)) throw new GradleException("Bad entry in wsee-tools.zip: " + entry.getName());
                    if (entry.isDirectory()) {
                        Files.createDirectories(target);
                    } else {
                        Files.createDirectories(target.getParent());
                        Files.copy(zip, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
        }
        Files.writeString(marker, hash);
        return tools;
    }

    /** A Python that can import the pack builder's packages: the configured one, else a private venv. */
    private String python(Path home, Path tools) throws IOException, InterruptedException {
        // The default is "python3"; the python.org installer for Windows only provides "python".
        List<String> candidates = getPython().get().equals("python3") ? List.of("python3", "python") : List.of(getPython().get());
        String configured = null;
        for (String candidate : candidates) {
            if (succeeds(List.of(candidate, "-c", "import sys; sys.exit(sys.version_info < (3, 9))"))) {
                configured = candidate;
                break;
            }
        }
        if (configured == null)
            throw new GradleException("wseeGpuPack needs Python 3.9 or newer, but '" + String.join("' and '", candidates)
                    + "' did not run or is older. Install Python 3.9 or newer, or set wsee { python = \"/path/to/python3\" }.");
        if (succeeds(List.of(configured, "-c", PROBE))) return configured;

        Path venv = home.resolve("venv");
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        String venvPython = venv.resolve(windows ? "Scripts/python.exe" : "bin/python").toString();
        if (Files.exists(Path.of(venvPython)) && succeeds(List.of(venvPython, "-c", PROBE))) return venvPython;
        if (getOffline().get())
            throw new GradleException("wseeGpuPack needs the Python packages numpy, scipy and pillow, and Gradle is offline. "
                    + "Install them for '" + configured + "' or run once without --offline.");
        getLogger().lifecycle("Installing numpy, scipy and pillow into {}", venv);
        run("Creating the Python environment (python -m venv)", List.of(configured, "-m", "venv", venv.toString()), false);
        run("Installing the Python packages (pip)", List.of(venvPython, "-m", "pip", "install", "--quiet",
                "--disable-pip-version-check", "-r", tools.resolve("requirements.txt").toString()), false);
        return venvPython;
    }

    /** Extracts the vanilla shaders the generators patch, once, from a client jar. */
    private void extractShaders(String python, Path tools) throws IOException, InterruptedException {
        Path vanilla = tools.resolve("vanilla-26.4");
        if (Files.exists(vanilla.resolve("assets/minecraft/shaders/core/entity.vsh"))) return;
        Object version = ((Map<?, ?>) new JsonSlurper().parse(vanilla.resolve("version.json").toFile())).get("id");
        Path jar = clientJar(version.toString());
        run("Extracting the vanilla shaders from " + jar, List.of(python, tools.resolve("extract_vanilla_shaders.py").toString(),
                "--jar", jar.toString(), "--out", vanilla.toString()), false);
    }

    private Path clientJar(String version) throws IOException, InterruptedException {
        if (getClientJar().isPresent()) return getClientJar().get().getAsFile().toPath();
        String home = System.getProperty("user.home"), appData = System.getenv("APPDATA");
        List<Path> launchers = new ArrayList<>(List.of(Path.of(home, ".minecraft"),
                Path.of(home, "Library/Application Support/minecraft")));
        if (appData != null) launchers.add(Path.of(appData, ".minecraft"));
        for (Path launcher : launchers) {
            Path jar = launcher.resolve("versions").resolve(version).resolve(version + ".jar");
            if (Files.isRegularFile(jar)) return jar;
        }
        Path cached = getCache().get().getAsFile().toPath().resolve("minecraft").resolve(version + ".jar");
        if (Files.isRegularFile(cached)) return cached;
        if (getOffline().get())
            throw new GradleException("wseeGpuPack needs a Minecraft " + version + " client jar and Gradle is offline. "
                    + "Set wsee { clientJar = file(\"/path/to/" + version + ".jar\") }.");
        return download(version, cached);
    }

    /** Downloads the official client jar from Mojang and checks its SHA-1. */
    private Path download(String version, Path target) throws IOException, InterruptedException {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20))
                .followRedirects(HttpClient.Redirect.NORMAL).build();
        ClientDownload source = clientDownload(client, version);
        getLogger().lifecycle("Downloading the Minecraft {} client jar for its shaders", version);
        Files.createDirectories(target.getParent());
        Path partial = target.resolveSibling(target.getFileName() + ".part");
        HttpResponse<Path> response = client.send(HttpRequest.newBuilder(URI.create(source.url())).build(),
                HttpResponse.BodyHandlers.ofFile(partial));
        if (response.statusCode() != 200)
            throw new GradleException("Downloading " + source.url() + " failed with HTTP " + response.statusCode());
        String sha1 = sha1(partial);
        if (!sha1.equalsIgnoreCase(source.sha1())) {
            Files.delete(partial);
            throw new GradleException("The downloaded Minecraft " + version + " client jar has SHA-1 " + sha1
                    + ", expected " + source.sha1());
        }
        Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING);
        return target;
    }

    record ClientDownload(String url, String sha1) {
    }

    /** Looks the client jar up in Mojang's version manifest. */
    static ClientDownload clientDownload(HttpClient client, String version) throws IOException, InterruptedException {
        Map<?, ?> manifest = (Map<?, ?>) json(client, MANIFEST);
        for (Object entry : (List<?>) manifest.get("versions")) {
            Map<?, ?> candidate = (Map<?, ?>) entry;
            if (!version.equals(candidate.get("id"))) continue;
            Map<?, ?> details = (Map<?, ?>) json(client, candidate.get("url").toString());
            Map<?, ?> jar = (Map<?, ?>) ((Map<?, ?>) details.get("downloads")).get("client");
            return new ClientDownload(jar.get("url").toString(), jar.get("sha1").toString());
        }
        throw new GradleException("Minecraft " + version + " is not in Mojang's version manifest. "
                + "Set wsee { clientJar = file(\"/path/to/" + version + ".jar\") }.");
    }

    private static Object json(HttpClient client, String url) throws IOException, InterruptedException {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(60)).build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200)
            throw new GradleException("Fetching " + url + " failed with HTTP " + response.statusCode());
        return new JsonSlurper().parseText(response.body());
    }

    static String sha1(Path file) throws IOException {
        try (InputStream stream = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            byte[] buffer = new byte[1 << 16];
            for (int read; (read = stream.read(buffer)) > 0; ) digest.update(buffer, 0, read);
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean succeeds(List<String> command) throws InterruptedException {
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            process.getOutputStream().close();
            return process.waitFor() == 0;
        } catch (IOException e) {
            return false;
        }
    }

    /** Runs a command; on failure the build fails with the command's output. */
    private void run(String what, List<String> command, boolean progress) throws IOException, InterruptedException {
        Process process;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
        } catch (IOException e) {
            throw new GradleException(what + " could not start '" + command.get(0) + "': " + e.getMessage());
        }
        process.getOutputStream().close();
        StringBuilder output = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            for (String line; (line = reader.readLine()) != null; ) {
                output.append(line).append('\n');
                if (progress) getLogger().lifecycle(line);
                else getLogger().info(line);
            }
        }
        int exit = process.waitFor();
        if (exit != 0)
            throw new GradleException(what + " failed (exit code " + exit + "):\n" + output.toString().stripTrailing());
    }
}
