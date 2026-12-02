package plugin;

import lib.Task;

public class FromReflection implements Task {
    @Override
    public String run() {
        try {
            Class<?> type = Class.forName("lib.Plain", true, Task.class.getClassLoader());
            Object plain = type.getConstructor().newInstance();
            return "constructed " + type.getDeclaredConstructors().length + " " + (plain != null);
        } catch (ReflectiveOperationException e) {
            return e.toString();
        }
    }
}
