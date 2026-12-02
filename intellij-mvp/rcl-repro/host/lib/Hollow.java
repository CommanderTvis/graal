package lib;

/** Abstract, with no subclass in the image. */
public abstract class Hollow implements Task {
    private final String name;

    protected Hollow() {
        this.name = "hollow";
    }

    public String greet() {
        return name;
    }

    public static String describe(Hollow hollow) {
        return hollow == null ? "none" : hollow.greet();
    }
}
