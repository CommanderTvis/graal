package plugin;

import lib.Runner;

/** The image calls run() on the object, which this class inherits from the image. */
public class FromVirtual extends Runner {
    @Override
    protected String name() {
        return "plugin";
    }
}
