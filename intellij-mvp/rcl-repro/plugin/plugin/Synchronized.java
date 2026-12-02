package plugin;

import lib.Counter;
import lib.Task;

public class Synchronized implements Task {
    @Override
    public String run() {
        Counter counter = new Counter();
        Thread[] threads = new Thread[4];
        for (int t = 0; t < threads.length; t++) {
            threads[t] = new Thread(() -> {
                for (int i = 0; i < 50_000; i++) {
                    counter.inc();
                    Counter.incTotal();
                }
            });
            threads[t].start();
        }
        try {
            for (Thread thread : threads) {
                thread.join();
            }
        } catch (InterruptedException e) {
            return e.toString();
        }
        return "count " + counter.get() + " total " + Counter.total() + " holds " + counter.holds();
    }
}
