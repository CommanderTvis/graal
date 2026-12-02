package plugin;

import lib.Task;

public class IndyInImage implements Task {
    @Override
    public String run() {
        try {
            return lib.Indy.all("p") + " | " + lib.Registry.lambdas("x", "y");
        } catch (Throwable e) {
            return e.toString();
        }
    }
}
