package plugin;

import lib.Hollow;

public class FromHollow extends Hollow {
    @Override
    public String run() {
        return greet();
    }
}
