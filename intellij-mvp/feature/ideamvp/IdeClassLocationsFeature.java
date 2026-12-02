package ideamvp;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.nativeimage.hosted.RuntimeClassInitialization;

/** Records the jar of each class of the application bundle in {@link IdeClassLocations}. */
public final class IdeClassLocationsFeature implements Feature {
    private static final String HOME = "/Contents/";

    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        RuntimeClassInitialization.initializeAtBuildTime(IdeClassLocations.class);
        /* In the order of the class path, so that the first jar wins, as for loading. */
        for (Path path : access.getApplicationClassPath()) {
            String file = path.toString();
            int home = file.indexOf(HOME);
            if (home >= 0 && file.endsWith(".jar")) {
                index(path, file.substring(home + HOME.length()));
            }
        }
        System.out.println("Located the classes of " + IdeClassLocations.PACKAGES.size() + " packages, and " +
                        IdeClassLocations.CLASSES.size() + " classes of split packages");
    }

    private static void index(Path path, String jar) {
        Map<String, String> found = new HashMap<>();
        try (JarFile file = new JarFile(path.toFile())) {
            for (JarEntry entry : (Iterable<JarEntry>) file.stream()::iterator) {
                String name = entry.getName();
                if (name.endsWith(".class") && !name.startsWith("META-INF/")) {
                    found.put(name.substring(0, name.length() - ".class".length()).replace('/', '.'), jar);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read the classes of " + path, e);
        }
        found.forEach((className, location) -> {
            int dot = className.lastIndexOf('.');
            String owner = IdeClassLocations.PACKAGES.putIfAbsent(dot < 0 ? "" : className.substring(0, dot), location);
            if (owner != null && !owner.equals(location)) {
                IdeClassLocations.CLASSES.putIfAbsent(className, location);
            }
        });
    }
}
