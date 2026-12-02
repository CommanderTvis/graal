package com.jetbrains;

/**
 * A service of this reproducer, which the registry of the cases binds to static methods of internal packages of
 * java.desktop, as JBR binds some of its services. The cases export sun.swing to the class path, so the proxy calls
 * isLocalDisplay directly, but not sun.awt, so it calls isInstanceOf through invokedynamic.
 */
@Service
@Provided
public interface ReproDesktop {
    boolean isLocalDisplay();

    boolean isInstanceOf(Object object, String type);
}
