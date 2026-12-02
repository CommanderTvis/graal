package lib;

public final class ListenerA implements Listener {
    private int changes;

    @Override
    public void change() {
        changes++;
    }

    @Override
    public String state() {
        return "a" + changes;
    }
}
