package lib;

/** Implements the listener, but nothing in the image extends or instantiates it. */
public abstract class ListenerBase implements Listener {
    protected int changes;

    @Override
    public void change() {
        changes += 2;
    }

    @Override
    public String state() {
        return prefix() + changes;
    }

    protected abstract String prefix();
}
