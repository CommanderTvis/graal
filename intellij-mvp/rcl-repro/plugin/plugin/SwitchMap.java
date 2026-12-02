package plugin;

import lib.Kind;
import lib.Switches;
import lib.Task;

public class SwitchMap implements Task {
    @Override
    public String run() {
        return Switches.label(Kind.SEEN) + " " + Switches.label(Kind.UNSEEN);
    }
}
