package plugin;

import lib.Task;
import lib.Util;

public class InterfaceStatic implements Task, Util {
    @Override
    public String run() {
        return Util.twice("s") + " " + greet();
    }
}
