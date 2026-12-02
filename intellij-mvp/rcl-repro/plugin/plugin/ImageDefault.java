package plugin;

import lib.Courtesies;
import lib.Polite;
import lib.Task;

/** Compiled image code calls a default method that no image class used. */
public class ImageDefault implements Task {
    @Override
    public String run() {
        return Courtesies.ask(new Polite()) + " / " + Courtesies.ask(() -> "lambda");
    }
}
