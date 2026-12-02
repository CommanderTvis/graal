package plugin;

import lib.Registry;
import lib.Task;

public class FromUnusedStatic implements Task {
    @Override
    public String run() {
        return Registry.lambdas("a", "b");
    }
}
