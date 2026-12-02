package ideamvp;

import java.util.HashMap;
import java.util.Map;

/**
 * Which jar of the application bundle each class comes from, as far as the build recorded it. The
 * IDE locates its files, such as the annotations of a JDK, next to the jar of a class, and the
 * classes of an image have no class files that would tell.
 */
final class IdeClassLocations {
    /* Jars are paths relative to the home of the IDE. Most packages come from a single jar. */
    static final Map<String, String> PACKAGES = new HashMap<>();
    static final Map<String, String> CLASSES = new HashMap<>();

    private IdeClassLocations() {
    }

    static String jarOf(Class<?> type) {
        String jar = CLASSES.get(type.getName());
        if (jar == null) {
            jar = PACKAGES.get(type.getPackageName());
        }
        String home = System.getProperty("idea.home.path");
        return jar == null || home == null ? null : home + "/" + jar;
    }
}
