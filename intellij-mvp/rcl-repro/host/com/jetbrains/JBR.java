package com.jetbrains;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.EnumMap;
import java.util.Map;
import java.util.function.Function;

/**
 * The entry point of the JBR API client, written for this reproducer after the protocol of JetBrains' client (the
 * jbr-api library): its static initializer passes the client's types to the bootstrap method of the runtime, which
 * returns the proxy of {@link ServiceApi}, or null where the runtime has no JBR API.
 */
public final class JBR {
    private static final ServiceApi api;
    private static final Throwable bootstrapException;

    static {
        ServiceApi a = null;
        Throwable exception = null;
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            Class<?> bootstrap = Class.forName("com.jetbrains.exported.JBRApiSupport");
            a = (ServiceApi) (Object) lookup.findStatic(bootstrap, "bootstrap", MethodType.methodType(Object.class, Class.class,
                            Class.class, Class.class, Class.class, Map.class, Function.class))
                            .invokeExact(ServiceApi.class, Service.class, Provided.class, Provides.class,
                                            Metadata.KNOWN_EXTENSIONS, Metadata.EXTENSION_EXTRACTOR);
        } catch (IllegalAccessException | ClassNotFoundException | NoSuchMethodException | NoSuchMethodError e) {
            exception = e;
        } catch (Throwable e) {
            Throwable t = e.getCause();
            if (t instanceof Error error) {
                throw error;
            }
            throw new Error(t);
        }
        api = a;
        bootstrapException = exception;
    }

    private JBR() {
    }

    /** True where the runtime implements the JBR API. */
    public static boolean isAvailable() {
        return api != null;
    }

    /** Why the runtime has no JBR API, if it has none because the bootstrap method is missing. */
    public static Throwable getBootstrapException() {
        return bootstrapException;
    }

    public static String getImplVersion() {
        return api == null ? "UNKNOWN" : api.getImplVersion();
    }

    public static boolean isExtensionSupported(Extensions extension) {
        return api != null && api.isExtensionSupported(extension);
    }

    public static WindowDecorations getWindowDecorations() {
        return getService(WindowDecorations.class);
    }

    public static ReproDesktop getReproDesktop() {
        return getService(ReproDesktop.class);
    }

    public static ReproCallbacks getReproCallbacks() {
        return getService(ReproCallbacks.class);
    }

    static <T> T getService(Class<T> interFace, Extensions... extensions) {
        return api == null ? null : api.getService(interFace, extensions);
    }

    /** What the runtime implements for the client, through a proxy. */
    @Service
    @Provided
    private interface ServiceApi {
        <T> T getService(Class<T> interFace);

        default <T> T getService(Class<T> interFace, Enum<?>... extensions) {
            return extensions.length == 0 ? getService(interFace) : null;
        }

        default String getImplVersion() {
            return "UNKNOWN";
        }

        default boolean isExtensionSupported(Enum<?> extension) {
            return false;
        }
    }

    @SuppressWarnings("rawtypes")
    private static final class Metadata {
        private static final Function<java.lang.reflect.Method, Extensions> EXTENSION_EXTRACTOR = m -> {
            Extension e = m.getAnnotation(Extension.class);
            return e == null ? null : e.value();
        };
        private static final Map<Extensions, Class[]> KNOWN_EXTENSIONS = new EnumMap<>(Extensions.class);
        static {
            for (Extensions e : Extensions.values()) {
                KNOWN_EXTENSIONS.putIfAbsent(e, new Class[0]);
            }
        }
    }
}
