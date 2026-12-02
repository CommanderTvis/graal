package plugin;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;

import lib.Bean;
import lib.Task;

/** Method handles of members that only the class file describes. */
public class ReflectHandle implements Task {
    @Override
    public String run() {
        try {
            Method hidden = Bean.class.getMethod("hidden");
            MethodHandle handle = MethodHandles.lookup().unreflect(hidden);
            Method secret = Bean.class.getDeclaredMethod("secret", String.class, int.class);
            secret.setAccessible(true);
            MethodHandle secretHandle = MethodHandles.lookup().unreflect(secret);
            Bean bean = new Bean("abc");
            return "handle " + (int) handle.invoke(bean) + " " + (String) secretHandle.invoke(bean, "-", 2);
        } catch (Throwable e) {
            return e.toString();
        }
    }
}
