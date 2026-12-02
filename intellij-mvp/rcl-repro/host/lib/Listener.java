package lib;

/** Like a message-bus topic: compiled image code calls it on whatever the publisher returns. */
public interface Listener {
    void change();

    String state();
}
