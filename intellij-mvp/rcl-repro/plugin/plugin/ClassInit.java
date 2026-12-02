package plugin;

import lib.Task;

public class ClassInit implements Task {
    @Override
    public String run() {
        return lib.Lazy.value();
    }
}
