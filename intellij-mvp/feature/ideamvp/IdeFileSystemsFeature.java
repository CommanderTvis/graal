package ideamvp;

import java.lang.reflect.Field;
import java.nio.file.spi.FileSystemProvider;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.graalvm.nativeimage.hosted.Feature;

import com.oracle.svm.core.jdk.buildtimeinit.FileSystemProviderBuildTimeInitSupport;

/**
 * Leaves the file system providers of the class path out of the image. The image captures installed
 * providers while it is built, which those of the IDE do not support: they would end up in the image
 * heap with the state of the build.
 */
public final class IdeFileSystemsFeature implements Feature {
    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        ClassLoader application = access.getApplicationClassLoader();
        List<FileSystemProvider> kept = new ArrayList<>();
        for (FileSystemProvider provider : FileSystemProvider.installedProviders()) {
            if (provider.getClass().getClassLoader() == application) {
                FileSystemProviderBuildTimeInitSupport.remove(provider.getScheme());
                System.out.println("Left out the file system provider " + provider.getClass().getName() + " for the scheme " + provider.getScheme());
            } else {
                kept.add(provider);
            }
        }
        /* An image that preserves java.base also captures the list of the JDK of the build itself. */
        if (!Boolean.getBoolean("ideamvp.runtimeClassLoading")) {
            return;
        }
        try {
            Field installed = FileSystemProvider.class.getDeclaredField("installedProviders");
            installed.setAccessible(true);
            installed.set(null, Collections.unmodifiableList(kept));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot replace the installed file system providers", e);
        }
    }
}
