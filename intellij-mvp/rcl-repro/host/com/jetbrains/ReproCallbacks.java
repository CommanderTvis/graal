package com.jetbrains;

/**
 * A service of this reproducer that passes an object of the client into the JDK: the JBR API wraps it in a proxy of
 * a JDK interface, which calls the client's methods.
 */
@Service
@Provided
public interface ReproCallbacks {
    String callBack(Callback callback, int n);

    @Provides
    interface Callback {
        String call(int n);
    }
}
