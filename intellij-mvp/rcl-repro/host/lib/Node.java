package lib;

/** Implementations are looked up by name and constructed through a method handle, as Caffeine does. */
public interface Node {
    String value();
}
