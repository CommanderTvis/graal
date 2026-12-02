package plugin;

import lib.Plain;
import lib.Polite;
import lib.Registrar;
import lib.Registry;
import lib.Task;

/** Hot virtual, interface, default and super calls from compiled loaded code to image methods without code. */
public class HotDispatch extends Plain implements Task {
    @Override
    public String unusedTag() {
        return super.unusedTag();
    }

    @Override
    public String run() {
        String which = System.getProperty("which", "all");
        long sum = 0;
        Registrar registrar = Registry.instance();
        Plain plain = new Plain();
        Polite polite = new Polite();
        for (int i = 0; i < 200_000; i++) {
            if (which.equals("all") || which.equals("itable")) {
                sum += registrar.unused("a").length() > 0 ? 1 : 0;
            }
            if (which.equals("all") || which.equals("vtable")) {
                sum += plain.unusedTag().length();
            }
            if (which.equals("all") || which.equals("default")) {
                sum += polite.please().length();
            }
            if (which.equals("all") || which.equals("super")) {
                sum += unusedTag().length();
            }
        }
        return "sum " + sum;
    }
}
