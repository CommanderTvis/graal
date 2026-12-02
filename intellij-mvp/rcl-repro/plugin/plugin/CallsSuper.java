package plugin;

import lib.Plain;
import lib.Task;

public class CallsSuper extends Plain implements Task {
    @Override
    public String tag() {
        return super.tag();
    }

    @Override
    public String run() {
        return tag();
    }
}
