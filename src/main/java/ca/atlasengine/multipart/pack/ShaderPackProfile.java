package ca.atlasengine.multipart.pack;

import java.util.Locale;
import java.util.Optional;

/**
 * Target GPU/driver shader table profile for WSEE resource packs.
 *
 * <p>NVIDIA Vulkan and Apple Silicon (MoltenVK) require opposite GLSL static table qualifiers
 * for full speed ({@code Private} globals on NVIDIA vs. {@code const} arrays on Metal), while
 * Mesa drivers (AMD RADV and Intel ANV) run both at identical full speed.
 */
public enum ShaderPackProfile {
    /**
     * Windows / Linux GPUs (NVIDIA, AMD, Intel). Uses {@code resource-pack.zip} with private
     * static lookup tables.
     */
    DEFAULT("default", "resource-pack.zip", "NVIDIA / AMD / Intel (Windows & Linux)"),

    /**
     * macOS / Apple Silicon (MoltenVK Metal). Uses {@code resource-pack-apple.zip} with
     * {@code const} static lookup tables promoted to Metal {@code constant} memory.
     */
    APPLE("apple", "resource-pack-apple.zip", "Apple Silicon (macOS)");

    private final String id;
    private final String fileName;
    private final String displayName;

    ShaderPackProfile(String id, String fileName, String displayName) {
        this.id = id;
        this.fileName = fileName;
        this.displayName = displayName;
    }

    /** Stable lowercase identifier stored in databases and commands ({@code "default"} or {@code "apple"}). */
    public String id() {
        return id;
    }

    /** Default zip filename emitted by {@code tools/build_gpu_pack.py}. */
    public String fileName() {
        return fileName;
    }

    /** Human-readable label shown in the pack chooser UI and chat messages. */
    public String displayName() {
        return displayName;
    }

    /** Parses user input or stored identifiers into a profile. */
    public static Optional<ShaderPackProfile> parse(String value) {
        if (value == null || value.isBlank()) return Optional.empty();
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "default", "pc", "windows", "linux", "nvidia", "amd", "intel", "vulkan", "standard" ->
                    Optional.of(DEFAULT);
            case "apple", "mac", "macos", "osx", "metal", "moltenvk", "silicon", "m1", "m2", "m3", "m4", "m5" ->
                    Optional.of(APPLE);
            default -> Optional.empty();
        };
    }
}
