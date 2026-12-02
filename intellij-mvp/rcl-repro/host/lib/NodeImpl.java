package lib;

/** Never instantiated by the image, with a constructor that is not public. */
final class NodeImpl implements Node {
    private final String value;

    NodeImpl(String value) {
        this.value = value;
    }

    @Override
    public String value() {
        return "node " + value;
    }
}
