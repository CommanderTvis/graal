package lib;

/** An enum switch, compiled by javac to a synthetic switch-map class. */
public final class Switches {
    public static String label(Kind kind) {
        switch (kind) {
            case SEEN:
                return "seen";
            case UNSEEN:
                return "unseen";
            default:
                return "?";
        }
    }
}
