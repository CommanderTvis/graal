package plugin;

import java.lang.reflect.Method;
import java.util.Arrays;

import lib.Task;

public class ReflectMethods implements Task {
    @Override
    public String run() {
        try {
            Class<?> type = Class.forName("lib.Bean", true, Task.class.getClassLoader());
            String declared = String.join(",", Arrays.stream(type.getDeclaredMethods()).map(Method::getName).sorted().toArray(String[]::new));
            long publicCount = Arrays.stream(type.getMethods()).filter(m -> m.getDeclaringClass() == type).count();
            Object bean = type.getConstructor(String.class).newInstance("x");
            Method secret = type.getDeclaredMethod("secret", String.class, int.class);
            secret.setAccessible(true);
            Object hidden = type.getMethod("hidden").invoke(bean);
            Object created = type.getMethod("created").invoke(null);
            Object name = type.getMethod("name").invoke(bean);
            return declared + " public=" + publicCount + " " + secret.invoke(bean, "ab", 2) + " " + hidden + " " + name + " created>0=" + (((Integer) created) > 0) +
                            " ctors=" + type.getDeclaredConstructors().length;
        } catch (ReflectiveOperationException e) {
            return e.toString();
        }
    }
}
