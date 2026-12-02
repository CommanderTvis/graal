package plugin;

import java.lang.reflect.Method;
import java.util.Arrays;

import lib.Registered;
import lib.Task;

/** Members that the image registered for queries only. */
public class ReflectRegistered implements Task {
    @Override
    public String run() {
        try {
            String declared = String.join(",", Arrays.stream(Registered.class.getDeclaredMethods()).map(Method::getName).sorted().toArray(String[]::new));
            Object instance = Registered.class.getConstructor(String.class).newInstance("q");
            Object invoked = Registered.class.getMethod("invoked").invoke(instance);
            Object queried = Registered.class.getMethod("queried", int.class).invoke(instance, 3);
            return "registered " + declared + " " + invoked + " " + queried;
        } catch (ReflectiveOperationException | Error e) {
            return e.toString();
        }
    }
}
