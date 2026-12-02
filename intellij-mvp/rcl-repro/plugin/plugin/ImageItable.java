package plugin;

import lib.NamerB;
import lib.Namers;
import lib.Task;

/** Compiled image code calls an interface method on an image class that only loaded code instantiates. */
public class ImageItable implements Task {
    @Override
    public String run() {
        return Namers.call(new NamerB()) + " " + Namers.call(new NamerB() {
        });
    }
}
