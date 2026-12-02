package plugin;

import lib.Circle;
import lib.Shape;
import lib.Shapes;
import lib.Task;

/** Compiled image code calls a virtual method on an image class that only loaded code instantiates. */
public class ImageVtable implements Task {
    @Override
    public String run() {
        return Shapes.describe(new Circle()) + " " + Shapes.describe(new Shape() {
            @Override
            public String area() {
                return "anonymous";
            }
        });
    }
}
