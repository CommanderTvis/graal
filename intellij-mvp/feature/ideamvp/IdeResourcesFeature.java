package ideamvp;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.nativeimage.hosted.RuntimeResourceAccess;

/**
 * Embeds everything on the class path that is not a class: descriptors, icons, message bundles, and
 * the like. A resource pattern gives the same result, but resolves each match against every entry of
 * the class path, which takes hours with the hundreds of jars of an IDE.
 */
public final class IdeResourcesFeature implements Feature {
    /* Files for other operating systems, and source maps. */
    private static final List<String> SKIPPED = List.of(".class", ".dll", ".exe", ".so", ".map");

    @Override
    @SuppressWarnings("deprecation")
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        Module module = access.getApplicationClassLoader().getUnnamedModule();
        int count = 0;
        long size = 0;
        for (Path path : access.getApplicationClassPath()) {
            if (!path.toString().endsWith(".jar")) {
                continue;
            }
            try (JarFile jar = new JarFile(path.toFile())) {
                for (JarEntry entry : (Iterable<JarEntry>) jar.stream()::iterator) {
                    String name = entry.getName();
                    if (entry.isDirectory() || SKIPPED.stream().anyMatch(name::endsWith)) {
                        continue;
                    }
                    try (InputStream stream = jar.getInputStream(entry)) {
                        byte[] content = stream.readAllBytes();
                        RuntimeResourceAccess.addResource(module, name, content);
                        count++;
                        size += content.length;
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException("Cannot read the resources of " + path, e);
            }
        }
        System.out.println("Embedded " + count + " resources, " + size / 1_000_000 + " MB");
    }
}
