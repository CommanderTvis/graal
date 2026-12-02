package lib;

public final class Bus {
    public static String fire(Listener listener) {
        listener.change();
        return listener.state();
    }
}
