package plugin;

import lib.Task;

public class FromClassPath implements Task {
    @Override
    public String run() {
        return extra.Absent.name();
    }
}
