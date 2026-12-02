package plugin;

import lib.Registrar;
import lib.Registry;
import lib.Task;

public class FromUnused implements Task {
    @Override
    public String run() {
        Registrar registrar = Registry.instance();
        String first = registrar.unused("ab");
        return first + " / " + registrar.known();
    }
}
