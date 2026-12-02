package lib;

public final class Registry {
    private static final class Impl implements Registrar {
        private final String prefix = "registered ";
        private int count;

        @Override
        public String known() {
            return prefix + count;
        }

        @Override
        public String unused(String name) {
            count += name.length();
            return decorate(prefix + name) + " " + known();
        }

        private static String decorate(String value) {
            return "[" + value + "]";
        }
    }

    private static final Registrar INSTANCE = new Impl();

    public static Registrar instance() {
        return INSTANCE;
    }

    /** Never called in the image. */
    public static String lambdas(String... names) {
        java.util.function.Function<String, String> upper = value -> value.toUpperCase(java.util.Locale.ROOT);
        StringBuilder result = new StringBuilder();
        for (String name : names) {
            result.append(upper.apply(name));
        }
        return result.toString();
    }
}
