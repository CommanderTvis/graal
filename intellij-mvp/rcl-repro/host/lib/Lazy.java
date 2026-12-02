package lib;

/** The image only names the class; its static initializer runs when loaded code first uses it. */
public final class Lazy {
    static final String VALUE;
    static int initCount;

    static {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < 3; i++) {
            builder.append(i);
        }
        VALUE = builder.toString();
        initCount++;
    }

    public static String value() {
        return VALUE + " inits " + initCount;
    }

    public static Class<?> type() {
        return Lazy.class;
    }
}
