package plugin;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

import lib.Plain;
import lib.Task;

public class FromHandle implements Task {
    @Override
    public String run() {
        try {
            MethodHandle constructor = MethodHandles.publicLookup().findConstructor(Plain.class, MethodType.methodType(void.class));
            Object plain = constructor.invoke();
            return "handle " + (plain != null);
        } catch (Throwable e) {
            return e.toString();
        }
    }
}
