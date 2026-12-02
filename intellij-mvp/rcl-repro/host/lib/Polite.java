package lib;

/** Never instantiated in the image; inherits the default method. */
public class Polite implements Courtesy {
    @Override
    public String who() {
        return "polite";
    }
}
