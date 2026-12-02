package lib;

public final class Asserts {
    public static String check(int value) {
        try {
            assert value > 0 : "not positive";
            return "passed " + value;
        } catch (AssertionError e) {
            return "assertion " + e.getMessage();
        }
    }
}
