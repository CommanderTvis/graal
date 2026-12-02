package plugin;

import lib.Task;

public class Nestmates implements Task {
    @Override
    public String run() {
        return lib.Outer.reveal();
    }
}
