package lib;

import java.lang.reflect.Method;
import java.util.Arrays;

/** Reflection in compiled image code over a class named only at run time. */
public final class Reflect {
    private Reflect() {
    }

    public static String describe(String className) throws ReflectiveOperationException {
        Class<?> type = Class.forName(className);
        String[] names = Arrays.stream(type.getDeclaredMethods()).map(Method::getName).sorted().toArray(String[]::new);
        Object instance = type.getDeclaredConstructor().newInstance();
        Method hidden = type.getMethod("hidden");
        return String.join(",", names) + " " + hidden.invoke(instance);
    }
}
