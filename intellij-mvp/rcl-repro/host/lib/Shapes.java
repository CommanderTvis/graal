package lib;

/** Compiled image code that dispatches through the vtable of whatever shape it gets. */
public final class Shapes {
    public static String describe(Shape shape) {
        return shape.area() + "/" + shape.kind();
    }
}
