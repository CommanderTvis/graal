package ideamvp;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.nativeimage.hosted.RuntimeJNIAccess;
import org.graalvm.nativeimage.hosted.RuntimeProxyCreation;
import org.graalvm.nativeimage.hosted.RuntimeReflection;

/**
 * Registers calls into the IDE that traced runs miss until a user triggers them: services, actions,
 * and extensions, all of which the IDE creates by name on first use, calls from native code,
 * listeners that the message bus implements with proxies, the classes of extension points, the
 * message bundles of the syntax libraries, and the classes of settings, which the IDE reads on every
 * start after the first and writes through their fields.
 */
public final class IdeCallbacksFeature implements Feature {
    /* The library of the macOS system menu calls into these classes, such as when a menu opens. */
    private static final String NATIVE_MENU_PACKAGE = "com.intellij.ui.mac.screenmenu.";
    private static final String SERVICE_ANNOTATION = "Lcom/intellij/openapi/components/Service;";
    /* The message bundles of the syntax libraries load their own class by its name. */
    private static final String SYNTAX_BUNDLE = "com/intellij/platform/syntax/i18n/ResourceBundle";
    /* Settings are read and written through the accessors and fields of their classes. */
    private static final List<String> SETTINGS = List.of("Lcom/intellij/openapi/components/State;", "Lcom/intellij/util/xmlb/annotations/",
                    "com/intellij/openapi/components/BaseState", "com/intellij/openapi/util/JDOMExternalizable", "com/intellij/openapi/util/DefaultJDOMExternalizer",
                    "com/intellij/psi/codeStyle/CommonCodeStyleSettings", "com/intellij/psi/codeStyle/CustomCodeStyleSettings");
    /* The IDE loads the class of an extension point before it looks at its extensions. */
    private static final Pattern EXTENSION_POINT = Pattern.compile("<extensionPoint\\s[^>]*>");
    private static final Pattern EXTENSION_POINT_CLASS = Pattern.compile("(interface|beanClass)\\s*=\\s*\"([\\w$.]+)\"");
    /* The classes that descriptors name for actions, groups, extensions, and listeners. */
    private static final Pattern CREATED = Pattern.compile("\\s(?:implementation|implementationClass|instance|factoryClass|class)\\s*=\\s*\"([\\w$.]+)\"");
    /* Off for an image of the platform alone, which has to be built with little memory. */
    private static final boolean EXTENSIONS = Boolean.parseBoolean(System.getProperty("ideamvp.registerExtensions", "true"));
    private static final Pattern SERVICE_ATTRIBUTE = Pattern.compile("serviceImplementation\\s*=\\s*\"([\\w$.]+)\"");

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        Set<String> upcalled = new LinkedHashSet<>();
        Set<String> listeners = new LinkedHashSet<>();
        Set<String> services = new LinkedHashSet<>();
        Set<String> bundles = new LinkedHashSet<>();
        Set<String> settings = new LinkedHashSet<>();
        Set<String> interfaces = new LinkedHashSet<>();
        Set<String> beans = new LinkedHashSet<>();
        Set<String> created = new LinkedHashSet<>();
        for (Path path : access.getApplicationClassPath()) {
            if (!path.toString().endsWith(".jar")) {
                continue;
            }
            try (JarFile jar = new JarFile(path.toFile())) {
                for (JarEntry entry : (Iterable<JarEntry>) jar.stream()::iterator) {
                    String name = entry.getName();
                    if (name.endsWith(".xml")) {
                        String content = read(jar, entry);
                        /* Descriptors include other files, so these are not only the files of plugins. */
                        Matcher creation = CREATED.matcher(content);
                        while (creation.find()) {
                            created.add(creation.group(1));
                        }
                        if (content.contains("<idea-plugin")) {
                            Matcher matcher = SERVICE_ATTRIBUTE.matcher(content);
                            while (matcher.find()) {
                                services.add(matcher.group(1));
                            }
                            Matcher point = EXTENSION_POINT.matcher(content);
                            while (point.find()) {
                                Matcher type = EXTENSION_POINT_CLASS.matcher(point.group());
                                while (type.find()) {
                                    (type.group(1).equals("interface") ? interfaces : beans).add(type.group(2));
                                }
                            }
                        }
                    }
                    if (!name.endsWith(".class")) {
                        continue;
                    }
                    String className = name.substring(0, name.length() - ".class".length()).replace('/', '.');
                    if (className.startsWith(NATIVE_MENU_PACKAGE)) {
                        upcalled.add(className);
                    }
                    /* Only classes of the IDE: libraries do not go through its services and bus. */
                    if (className.startsWith("com.intellij.") || className.startsWith("org.jetbrains.")) {
                        if (className.endsWith("Listener")) {
                            listeners.add(className);
                        }
                        String content = read(jar, entry);
                        if (content.contains(SERVICE_ANNOTATION)) {
                            services.add(className);
                        }
                        if (content.contains(SYNTAX_BUNDLE)) {
                            bundles.add(className);
                        }
                        if (SETTINGS.stream().anyMatch(content::contains)) {
                            settings.add(className);
                        }
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException("Cannot read the classes of " + path, e);
            }
        }
        for (String className : upcalled) {
            Class<?> type = access.findClassByName(className);
            if (type != null) {
                RuntimeJNIAccess.register(type);
                RuntimeJNIAccess.register(type.getDeclaredConstructors());
                RuntimeJNIAccess.register(type.getDeclaredMethods());
                RuntimeJNIAccess.register(type.getDeclaredFields());
            }
        }
        int proxies = 0;
        for (String className : listeners) {
            Class<?> type = access.findClassByName(className);
            if (type != null && type.isInterface()) {
                RuntimeProxyCreation.register(type);
                proxies++;
            }
        }
        for (String className : bundles) {
            Class<?> type = access.findClassByName(className);
            if (type != null) {
                RuntimeReflection.register(type);
            }
        }
        for (String className : settings) {
            try {
                Class<?> type = access.findClassByName(className);
                if (type == null) {
                    continue;
                }
                /* A state is often a nested class, and inherits accessors from its superclasses. */
                for (Class<?> part = type; part != null && part.getName().startsWith("com.intellij."); part = part.getSuperclass()) {
                    registerBean(part);
                }
                for (Class<?> nested : type.getDeclaredClasses()) {
                    registerBean(nested);
                }
            } catch (LinkageError e) {
                /* Settings of a part that the distribution does not have. */
            }
        }
        for (String className : interfaces) {
            Class<?> type = access.findClassByName(className);
            if (type != null) {
                RuntimeReflection.register(type);
                try {
                    /* Proxies of keyed extensions invoke the methods of the interface reflectively. */
                    RuntimeReflection.register(type.getDeclaredMethods());
                } catch (LinkageError e) {
                    /* A signature of a part that the distribution does not have. */
                }
            }
        }
        for (String className : beans) {
            try {
                Class<?> type = access.findClassByName(className);
                if (type != null) {
                    /* The attributes of an extension are written into the fields of its bean. */
                    registerBean(type);
                }
            } catch (LinkageError e) {
                /* A bean of a part that the distribution does not have. */
            }
        }
        int registeredServices = registerConstructors(access, services);
        int registeredCreated = EXTENSIONS ? registerConstructors(access, created) : 0;
        System.out.println("Registered " + registeredServices + " services, " + registeredCreated + " actions, extensions, and listeners, " + bundles.size() + " users of syntax bundles, " + settings.size() + " settings classes, " + interfaces.size() + " interfaces and " + beans.size() + " beans of extension points, " + upcalled.size() + " classes that native code calls, and " + proxies + " listener proxies");
    }

    private static int registerConstructors(BeforeAnalysisAccess access, Set<String> classNames) {
        int registered = 0;
        for (String className : classNames) {
            try {
                Class<?> type = access.findClassByName(className);
                if (type != null) {
                    RuntimeReflection.register(type);
                    RuntimeReflection.register(type.getDeclaredConstructors());
                    registered++;
                }
            } catch (LinkageError e) {
                /* A class of a part that the distribution does not have. */
            }
        }
        return registered;
    }

    private static void registerBean(Class<?> type) {
        RuntimeReflection.register(type);
        RuntimeReflection.register(type.getDeclaredConstructors());
        RuntimeReflection.register(type.getDeclaredFields());
        for (Method method : type.getDeclaredMethods()) {
            String name = method.getName();
            if (method.getParameterCount() <= 1 && (name.startsWith("get") || name.startsWith("set") || name.startsWith("is"))) {
                RuntimeReflection.register(method);
            }
        }
    }

    /* Bytes become characters one to one, which keeps the ASCII names that are searched for. */
    private static String read(JarFile jar, JarEntry entry) throws IOException {
        try (InputStream stream = jar.getInputStream(entry)) {
            return new String(stream.readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }
}
