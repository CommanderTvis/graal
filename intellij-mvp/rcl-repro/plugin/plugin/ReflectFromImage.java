package plugin;

import lib.Task;

public class ReflectFromImage implements Task {
    @Override
    public String run() {
        try {
            return "image " + lib.Reflect.describe("lib.Bean");
        } catch (ReflectiveOperationException e) {
            return e.toString();
        }
    }
}
