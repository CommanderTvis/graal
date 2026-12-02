package lib;

/** Static, private and default methods of an interface that nothing in the image calls. */
public interface Util {
    static String twice(String value) {
        return helper(value) + helper(value);
    }

    private static String helper(String value) {
        return "<" + value + ">";
    }

    default String greet() {
        return secret() + " " + twice("u");
    }

    private String secret() {
        return "util";
    }
}
