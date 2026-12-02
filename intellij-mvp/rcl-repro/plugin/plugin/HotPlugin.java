package plugin;


import lib.Task;

/** The loops of HotImage in a class that is loaded at run time. */
public class HotPlugin implements Task {
    @Override
    public String run() {
        StringBuilder times = new StringBuilder();
        int result = 0;
        for (int r = 0; r < 60; r++) {
            long start = System.nanoTime();
            result = PluginLoops.spin(200_000) + new PluginLoops(r).step(1000);
            long micros = (System.nanoTime() - start) / 1000;
            if (r < 4 || r % 10 == 9) {
                times.append(' ').append(r).append(':').append(micros).append("us");
            }
        }
        long start = System.nanoTime();
        long once = PluginLoops.longSpin(200_000_000);
        long millis = (System.nanoTime() - start) / 1_000_000;
        times.append(" once:").append(millis).append("ms");
        return "result " + result + " " + once + times;
    }
}
