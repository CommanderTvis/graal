package lib;

public final class Api {
    private static Api instance = new Api();
    private final String name;

    private Api() {
        this.name = "api";
    }

    public static Api get() {
        return instance;
    }

    public String name() {
        return name;
    }
}
