package ca.atlasengine.resourcepack;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Turns names taken from a model file into names the client accepts in a resource pack.
 * <p>
 * Blockbench and the file system allow any name (capitals, spaces, accents, {@code :}), while a
 * resource location only allows {@code [a-z0-9._-]}; the client silently drops anything else.
 * One instance covers one scope (the bones of a model, the states of a model, all models): the
 * same name always gets the same result, and two names that would clean up to the same text get
 * different results, so {@code Left Leg} and {@code left leg} do not overwrite each other.
 * <p>
 * Only pack paths use these names. Code keeps addressing models, bones, states and animations by
 * their original names.
 */
@org.jetbrains.annotations.ApiStatus.Internal
public final class ResourceNames {
    private static final Pattern INVALID = Pattern.compile("[^a-z0-9._-]");
    private static final Pattern ONLY_DOTS = Pattern.compile("\\.+");

    private final boolean path;
    private final Map<String, String> assigned = new HashMap<>();
    private final Set<String> used = new HashSet<>();

    private ResourceNames(boolean path) {
        this.path = path;
    }

    /** Names that are one path segment each: a {@code /} in a name is replaced. */
    public static ResourceNames segments() {
        return new ResourceNames(false);
    }

    /** Names that are paths: {@code /} separates segments and is kept. */
    public static ResourceNames paths() {
        return new ResourceNames(true);
    }

    /** The pack name of {@code name}, unique within this scope and stable across calls. */
    public String of(String name) {
        String known = assigned.get(name);
        if (known != null) return known;

        String base = path ? path(name) : segment(name);
        String candidate = base;
        for (int n = 2; !used.add(candidate); n++) candidate = base + "_" + n;
        assigned.put(name, candidate);
        return candidate;
    }

    /** One legal path segment: lowercase, every other character replaced by {@code _}. */
    public static String segment(String name) {
        String cleaned = INVALID.matcher(name.toLowerCase(Locale.ROOT)).replaceAll("_");
        // "", "." and ".." are not usable file names
        if (cleaned.isEmpty()) return "_";
        if (ONLY_DOTS.matcher(cleaned).matches()) return cleaned.replace('.', '_');
        return cleaned;
    }

    /** A legal path: each {@code /}-separated segment cleaned by {@link #segment(String)}. */
    public static String path(String name) {
        StringBuilder result = new StringBuilder();
        for (String part : name.replace('\\', '/').split("/")) {
            if (part.isEmpty()) continue;
            if (!result.isEmpty()) result.append('/');
            result.append(segment(part));
        }
        return result.isEmpty() ? "_" : result.toString();
    }
}
