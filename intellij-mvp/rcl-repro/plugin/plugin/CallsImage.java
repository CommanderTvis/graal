package plugin;

import lib.Task;

/** A hot loop of a loaded class that compiled code turns into calls to an image method without code. */
public class CallsImage implements Task {
    @Override
    public String run() {
        long sum = 0;
        for (int r = 0; r < 20; r++) {
            for (int i = 0; i < 100_000; i++) {
                sum += lib.Fresh.m1(i);
            }
        }
        return "sum " + sum;
    }
}
