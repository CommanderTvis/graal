package ideamvp;

import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.nio.file.FileSystem;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.function.Predicate;

import com.oracle.svm.core.annotate.Alias;
import com.oracle.svm.core.annotate.RecomputeFieldValue;
import com.oracle.svm.core.annotate.Substitute;
import com.oracle.svm.core.annotate.TargetClass;

/** Replaces methods of the JDK that the IDE calls and that an image cannot run. */
final class IdeSubstitutions {
    /* A selection of plugins may leave out a class that is substituted. */
    static final class IsOnTheClassPath implements Predicate<String> {
        @Override
        public boolean test(String className) {
            try {
                Class.forName(className, false, IdeSubstitutions.class.getClassLoader());
                return true;
            } catch (ClassNotFoundException e) {
                return false;
            }
        }
    }

    /* The classes of the IDE have no class files, from whose location it derives their jar. */
    @TargetClass(className = "com.intellij.openapi.application.PathManager")
    static final class Target_com_intellij_openapi_application_PathManager {
        @Alias
        private static native String extractRoot(URL resourceURL, String resourcePath);

        @Substitute
        public static String getResourceRoot(Class<?> type, String path) {
            /* The class file of a traced run may be an embedded resource, whose URL names no file. */
            String jar = path.endsWith(".class") ? IdeClassLocations.jarOf(type) : null;
            if (jar != null) {
                return jar;
            }
            URL url = type.getResource(path);
            if (url == null) {
                url = ClassLoader.getSystemResource(path.substring(1));
            }
            return url == null ? null : extractRoot(url, path);
        }
    }

    /*
     * Advice about the Java runtime that the IDE runs on, which an executable has none of to switch
     * or to configure.
     */
    @TargetClass(className = "com.intellij.idea.SystemHealthMonitor")
    static final class Target_com_intellij_idea_SystemHealthMonitor {
        @Substitute
        private void checkRuntimeVersion() {
        }

        @Substitute
        private void checkReservedCodeCacheSize() {
        }
    }

    /*
     * The IDE asks whether the embedded browser is a part of the Java runtime by looking for the class
     * file of one of its classes, and logs an error here, where there is none. It is a plugin.
     */
    @TargetClass(className = "com.intellij.ui.jcef.JBCefApp", onlyWith = IsOnTheClassPath.class)
    static final class Target_com_intellij_ui_jcef_JBCefApp {
        @Substitute
        private static boolean isJcefFromJbr() {
            return false;
        }
    }

    /* The IDE asks for the properties of debug agents, whose native method ends the process here. */
    @TargetClass(className = "jdk.internal.vm.VMSupport")
    static final class Target_jdk_internal_vm_VMSupport {
        @Substitute
        public static Properties getAgentProperties() {
            return new Properties();
        }
    }

    /*
     * The IDE reads the classes of a project JDK through the jrt file system of that JDK. The
     * original method loads the file system of the JDK from its jrt-fs.jar, and an image cannot load
     * classes. The built-in file system reads the module image of the other JDK instead, which works
     * for JDKs that share its format.
     */
    @TargetClass(className = "jdk.internal.jrtfs.JrtFileSystemProvider")
    static final class Target_jdk_internal_jrtfs_JrtFileSystemProvider {
        @Substitute
        private FileSystem newFileSystem(String targetHome, URI uri, Map<String, ?> env) throws IOException {
            Map<String, Object> remaining = new HashMap<>(env);
            remaining.remove("java.home");
            synchronized (Target_jdk_internal_jrtfs_SystemImage.class) {
                Path own = Target_jdk_internal_jrtfs_SystemImage.moduleImageFile;
                Target_jdk_internal_jrtfs_SystemImage.moduleImageFile = own.getFileSystem().getPath(targetHome, "lib", "modules");
                try {
                    return (FileSystem) (Object) new Target_jdk_internal_jrtfs_JrtFileSystem(this, remaining);
                } finally {
                    Target_jdk_internal_jrtfs_SystemImage.moduleImageFile = own;
                }
            }
        }
    }

    @TargetClass(className = "jdk.internal.jrtfs.SystemImage")
    static final class Target_jdk_internal_jrtfs_SystemImage {
        @Alias @RecomputeFieldValue(kind = RecomputeFieldValue.Kind.FromAlias, isFinal = false) //
        static Path moduleImageFile = null;
    }

    @TargetClass(className = "jdk.internal.jrtfs.JrtFileSystem")
    static final class Target_jdk_internal_jrtfs_JrtFileSystem {
        @Alias
        @SuppressWarnings("unused")
        Target_jdk_internal_jrtfs_JrtFileSystem(Target_jdk_internal_jrtfs_JrtFileSystemProvider provider, Map<String, ?> env) throws IOException {
        }
    }
}
