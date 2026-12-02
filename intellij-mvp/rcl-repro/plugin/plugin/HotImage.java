package plugin;

import lib.Loops;
import lib.Task;

/** Hot loops inside image methods whose bodies come from the class file. */
public class HotImage implements Task {
    @Override
    public String run() {
        StringBuilder times = new StringBuilder();
        int result = 0;
        for (int r = 0; r < 60; r++) {
            long start = System.nanoTime();
            result = Loops.spin(200_000) + new Loops(r).step(1000);
            long micros = (System.nanoTime() - start) / 1000;
            if (r < 4 || r % 10 == 9) {
                times.append(' ').append(r).append(':').append(micros).append("us");
            }
        }
        long start = System.nanoTime();
        long once = Loops.longSpin(200_000_000);
        long millis = (System.nanoTime() - start) / 1_000_000;
        times.append(" once:").append(millis).append("ms");
        return "result " + result + " " + once + times;
    }
}
