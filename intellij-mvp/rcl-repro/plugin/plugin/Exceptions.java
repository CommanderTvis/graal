package plugin;

import lib.Errors;
import lib.Task;

public class Exceptions implements Task {
    @Override
    public String run() {
        String divide;
        try {
            divide = "divided " + Errors.divide(1, 0);
        } catch (ArithmeticException e) {
            StackTraceElement top = e.getStackTrace()[0];
            divide = "arithmetic at " + top.getClassName() + "." + top.getMethodName() + ":" + top.getLineNumber();
        }
        return Errors.guard(() -> {
            throw new IllegalStateException("plugin");
        }) + ", " + Errors.guard(() -> {
        }) + ", " + Errors.where() + ", " + divide;
    }
}
