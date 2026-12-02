package lib;

/** Never instantiated in the image: only loaded code creates it. */
public final class Circle extends Shape {
    private final int radius = 2;

    @Override
    public String area() {
        return "circle " + radius;
    }

    @Override
    public String kind() {
        return "round";
    }
}
