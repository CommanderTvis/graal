package lib;

/** Compiled image code that dispatches through an itable. */
public final class Namers {
    public static String call(Namer namer) {
        return "name " + namer.name();
    }
}
