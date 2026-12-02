package plugin;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;

import lib.Loops;
import lib.Plain;
import lib.Task;

/** Method handles and reflection that reach image methods without code. */
public class HandleToImage implements Task {
    @Override
    public String run() {
        StringBuilder result = new StringBuilder();
        try {
            MethodHandle spin = MethodHandles.publicLookup().findStatic(Loops.class, "spin", MethodType.methodType(int.class, int.class));
            result.append("static ").append((int) spin.invokeExact(3));
        } catch (Throwable e) {
            result.append("static ").append(e);
        }
        try {
            MethodHandle tag = MethodHandles.publicLookup().findVirtual(Plain.class, "unusedTag", MethodType.methodType(String.class));
            result.append(", virtual ").append((String) tag.invokeExact(new Plain()));
        } catch (Throwable e) {
            result.append(", virtual ").append(e);
        }
        try {
            Method method = Loops.class.getMethod("spin", int.class);
            result.append(", reflect ").append(method.invoke(null, 3));
        } catch (Throwable e) {
            result.append(", reflect ").append(e);
        }
        try {
            Method method = Plain.class.getMethod("unusedTag");
            result.append(", reflect virtual ").append(method.invoke(new Plain()));
        } catch (Throwable e) {
            result.append(", reflect virtual ").append(e);
        }
        try {
            /* What an invocation handler of a proxy does with the methods of the interface. */
            Method method = lib.Listener.class.getMethod("state");
            Object state = method.invoke(new lib.ListenerA());
            result.append(", reflect interface ").append(state);
        } catch (Throwable e) {
            result.append(", reflect interface ").append(e.getClass().getSimpleName());
        }
        return result.toString();
    }
}
