package lib;

/** An interface whose implementation in the image has a method that nothing in the image calls. */
public interface Registrar {
    String known();

    String unused(String name);
}
