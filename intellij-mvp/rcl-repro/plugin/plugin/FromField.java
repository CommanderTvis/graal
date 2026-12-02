package plugin;

import lib.Kind;
import lib.Task;

public class FromField implements Task {
    @Override
    public String run() {
        Kind.label = "written " + Kind.label;
        return Kind.UNSEEN.name() + " " + Kind.label + " " + Kind.SEEN.note;
    }
}
