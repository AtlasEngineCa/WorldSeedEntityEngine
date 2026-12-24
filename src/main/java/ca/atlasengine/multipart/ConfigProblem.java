package ca.atlasengine.multipart;

import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.Nullable;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Red lines in the console for what the server's admin has to put right. {@code NO_COLOR} in the environment turns the color off. */
@ApiStatus.Internal
public final class ConfigProblem {
    private static final Logger LOGGER = System.getLogger(ConfigProblem.class.getName());
    private static final boolean PLAIN = System.getenv("NO_COLOR") != null && !System.getenv("NO_COLOR").isEmpty();
    private static final Set<String> REPORTED = ConcurrentHashMap.newKeySet();
    private static final Set<String> PROPERTIES = Set.of("wsee.turnSpeed", "wsee.frameCache.curves", "wsee.frameCache.frames",
            "wsee.gpu.detailDistance", "wsee.gpu.cullDistance", "wsee.gpu.modelBytesPerSecond", "wsee.gpu.fitBudgetMicros",
            "wsee.gpu.curveCacheSize", "wsee.gpu.fillCurves", "wsee.gpu.fitThreads", "wsee.gpu.poseThreads");

    private ConfigProblem() {}

    public static String red(String message) { return PLAIN ? message : "\u001B[31m" + message + "\u001B[0m"; }

    /** Logs a problem in red, the first time it comes up. */
    public static void report(String message) { report(message, null); }

    public static void report(String message, @Nullable Throwable cause) {
        if (!REPORTED.add(message)) return;
        if (cause == null) LOGGER.log(Level.ERROR, red(message)); else LOGGER.log(Level.ERROR, red(message), cause);
    }

    /** A number from a JVM property. One that is no number or too small is reported, and the default is used. */
    public static double number(String property, double fallback, double least) {
        String value = System.getProperty(property);
        if (value == null) return fallback;
        try {
            double number = Double.parseDouble(value.trim());
            if (Double.isFinite(number) && number >= least) return number;
        } catch (NumberFormatException invalid) { /* reported below */ }
        invalid(property, value, "a number", least, fallback);
        return fallback;
    }

    /** The same for a whole number. */
    public static long whole(String property, long fallback, long least, long most) {
        String value = System.getProperty(property);
        if (value == null) return fallback;
        try {
            long number = Long.decode(value.trim());
            if (number >= least && number <= most) return number;
        } catch (NumberFormatException invalid) { /* reported below */ }
        invalid(property, value, "a whole number", least, fallback);
        return fallback;
    }

    public static int whole(String property, int fallback, int least) { return (int) whole(property, fallback, least, Integer.MAX_VALUE); }

    private static void invalid(String property, String value, String kind, double least, double fallback) {
        report("-D" + property + "=" + value + " is not valid: expected " + kind + " of at least " + plain(least) + ". Using the default, " + plain(fallback) + ".");
    }
    private static String plain(double number) { return number == Math.rint(number) ? Long.toString((long) number) : Double.toString(number); }

    /** Reports {@code -Dwsee...} properties that do not exist, such as misspelled ones. */
    static void checkProperties() {
        for (String name : System.getProperties().stringPropertyNames())
            if (name.startsWith("wsee.") && !PROPERTIES.contains(name))
                report("-D" + name + " is not a WSEE setting and does nothing. The settings are listed in "
                        + "https://github.com/AtlasEngineCa/WorldSeedEntityEngine/blob/master/docs/api.md#gpusettings");
    }
}
