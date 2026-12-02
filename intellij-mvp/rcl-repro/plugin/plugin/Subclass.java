package plugin;

import lib.Base;

public class Subclass extends Base {
    public Subclass() {
        super(7);
    }

    @Override
    public String run() {
        return "arity " + arity();
    }
}
