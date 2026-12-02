package plugin;

import lib.Plain;
import lib.Task;

/** A super call to an image method that nothing in the image calls. */
public class SuperUnused extends Plain implements Task {
    @Override
    public String unusedTag() {
        return "sub " + super.unusedTag();
    }

    @Override
    public String run() {
        return unusedTag() + " / " + new Plain().unusedTag();
    }
}
