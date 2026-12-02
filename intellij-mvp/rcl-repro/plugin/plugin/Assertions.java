package plugin;

import lib.Asserts;
import lib.Task;

public class Assertions implements Task {
    @Override
    public String run() {
        return Asserts.check(1) + ", " + Asserts.check(-1);
    }
}
