package ca.atlasengine.multipart.pack;

import net.minestom.server.entity.Player;
import ca.atlasengine.multipart.ModelEngine;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;

/**
 * Holds the server's resource pack variants (default NVIDIA/AMD/Intel pack, optional Apple Silicon
 * Metal pack, and optional CPU-only fallback pack) and decides which pack to serve from a player's
 * {@link PlayerRenderSettings}.
 */
public final class ResourcePackBundle {

    /**
     * Metadata for one downloadable resource pack zip.
     */
    public record PackEntry(
            ShaderPackProfile profile,
            Path file,
            String sha1,
            @Nullable URI uri
    ) {
        public PackEntry {
            Objects.requireNonNull(profile, "profile must not be null");
            Objects.requireNonNull(file, "file must not be null");
            Objects.requireNonNull(sha1, "sha1 must not be null");
        }

        /** Returns a copy of this entry with a download URI attached. */
        public PackEntry withUri(URI downloadUri) {
            return new PackEntry(profile, file, sha1, Objects.requireNonNull(downloadUri, "downloadUri must not be null"));
        }
    }

    /** The pack without shaders that {@code tools/build_gpu_pack.py} writes next to the GPU packs. */
    public static final String LEGACY_FILE_NAME = "resource-pack-legacy.zip";

    private final PackEntry defaultPack;
    private final @Nullable PackEntry applePack;
    private final @Nullable PackEntry cpuPack;

    public ResourcePackBundle(
            PackEntry defaultPack,
            @Nullable PackEntry applePack,
            @Nullable PackEntry cpuPack
    ) {
        this.defaultPack = Objects.requireNonNull(defaultPack, "defaultPack must not be null");
        this.applePack = applePack;
        this.cpuPack = cpuPack;
    }

    /**
     * Loads {@code resource-pack.zip} and (when present) {@code resource-pack-apple.zip} from a
     * WSEE GPU pack output directory (e.g. {@code build/wsee/gpu-pack} or {@code build/demo-gpu-pack}).
     */
    public static ResourcePackBundle fromDirectory(Path packDirectory) throws IOException {
        return fromDirectory(packDirectory, null);
    }

    /**
     * Loads {@code resource-pack.zip}, optional {@code resource-pack-apple.zip}, and the CPU pack:
     * {@code cpuPackFile}, or {@code resource-pack-legacy.zip} from the directory when that is null.
     * The CPU pack must use the same item IDs as the GPU pack; the legacy zip does.
     */
    public static ResourcePackBundle fromDirectory(Path packDirectory, @Nullable Path cpuPackFile) throws IOException {
        Objects.requireNonNull(packDirectory, "packDirectory must not be null");
        Path defaultZip = packDirectory.resolve(ShaderPackProfile.DEFAULT.fileName());
        if (!Files.isRegularFile(defaultZip)) {
            throw new IOException("Default resource pack not found: " + defaultZip.toAbsolutePath());
        }
        PackEntry defaultEntry = entryOf(ShaderPackProfile.DEFAULT, defaultZip);
        Path appleZip = packDirectory.resolve(ShaderPackProfile.APPLE.fileName());
        PackEntry appleEntry = Files.isRegularFile(appleZip) ? entryOf(ShaderPackProfile.APPLE, appleZip) : null;
        // Without an explicit CPU pack, the builder's shader-free copy of the pack serves legacy players.
        Path cpuZip = cpuPackFile != null ? cpuPackFile : packDirectory.resolve(LEGACY_FILE_NAME);
        PackEntry cpuEntry = Files.isRegularFile(cpuZip) ? entryOf(ShaderPackProfile.DEFAULT, cpuZip) : null;
        return new ResourcePackBundle(defaultEntry, appleEntry, cpuEntry);
    }

    /** Creates a single-pack bundle (for example CPU-only fallback mode). */
    public static ResourcePackBundle single(Path zipFile) throws IOException {
        PackEntry entry = entryOf(ShaderPackProfile.DEFAULT, zipFile);
        return new ResourcePackBundle(entry, null, null);
    }

    /** Creates a {@link PackEntry} by hashing {@code zipFile} with SHA-1. */
    public static PackEntry entryOf(ShaderPackProfile profile, Path zipFile) throws IOException {
        return new PackEntry(profile, zipFile.toAbsolutePath(), sha1Hex(zipFile), null);
    }

    public PackEntry defaultPack() {
        return defaultPack;
    }

    public Optional<PackEntry> applePack() {
        return Optional.ofNullable(applePack);
    }

    public Optional<PackEntry> cpuPack() {
        return Optional.ofNullable(cpuPack);
    }

    /** Returns {@code true} if both default and Apple Silicon shader packs are present. */
    public boolean hasAppleVariant() {
        return applePack != null;
    }

    /**
     * Selects the exact pack to send based on the player's {@link PlayerRenderSettings}.
     *
     * <ul>
     *   <li>If {@code !settings.gpuEnabled()} and a CPU pack is configured, returns {@code cpuPack}.</li>
     *   <li>If {@code settings.effectiveProfile() == APPLE} and an Apple pack is available, returns {@code applePack}.</li>
     *   <li>Otherwise returns {@code defaultPack}.</li>
     * </ul>
     */
    public PackEntry resolve(PlayerRenderSettings settings) {
        Objects.requireNonNull(settings, "settings must not be null");
        if (!settings.gpuEnabled() && cpuPack != null) {
            return cpuPack;
        }
        if (settings.effectiveProfile() == ShaderPackProfile.APPLE && applePack != null) {
            return applePack;
        }
        return defaultPack;
    }

    /**
     * Looks up {@code player}'s current {@link PlayerRenderSettings} via {@link ModelEngine#getPlayerSettings(Player)}
     * and resolves the pack to send.
     */
    public PackEntry resolveForPlayer(Player player) {
        return resolve(ModelEngine.getPlayerSettings(player));
    }

    /** Returns a copy of this bundle with download URIs populated by {@code uriBuilder}. */
    public ResourcePackBundle withUris(java.util.function.Function<PackEntry, URI> uriBuilder) {
        Objects.requireNonNull(uriBuilder, "uriBuilder must not be null");
        return new ResourcePackBundle(
                defaultPack.withUri(uriBuilder.apply(defaultPack)),
                applePack != null ? applePack.withUri(uriBuilder.apply(applePack)) : null,
                cpuPack != null ? cpuPack.withUri(uriBuilder.apply(cpuPack)) : null
        );
    }

    public static String sha1Hex(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            try (InputStream is = Files.newInputStream(file)) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = is.read(buffer)) > 0) {
                    digest.update(buffer, 0, read);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-1 algorithm unavailable", e);
        }
    }
}
