package plugin;

import lib.Greeter;
import lib.Task;

public class FromDefault implements Task, Greeter {
    @Override
    public String run() {
        return hello();
    }
}
