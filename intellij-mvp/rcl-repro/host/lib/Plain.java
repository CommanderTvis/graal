package lib;

public class Plain implements Greeter {
    public String tag() {
        return "plain";
    }

    /** Nothing in the image calls it. */
    public String unusedTag() {
        return "unused " + tag();
    }
}
