package lib;

/** Registered as a type only: its members can be queried, but only {@link #invoked} invoked. */
public class Registered {
    private final String value;

    public Registered() {
        this("registered");
    }

    public Registered(String value) {
        this.value = value;
    }

    public String invoked() {
        return value;
    }

    public String queried(int times) {
        return value.repeat(times);
    }

    public static String describe() {
        return new Registered().invoked();
    }
}
