package plugin;

import lib.Task;

public class ReflectForName implements Task {
    @Override
    public String run() {
        try {
            Class<?> absent = Class.forName("extra.Absent");
            Object name = absent.getMethod("name").invoke(null);
            Class<?> viaLoader = Class.forName("extra.JarService", false, ClassLoader.getSystemClassLoader());
            return "forName " + name + " " + viaLoader.getSimpleName() + " " + (absent.getClassLoader() == ClassLoader.getSystemClassLoader());
        } catch (ReflectiveOperationException e) {
            return e.toString();
        }
    }
}
