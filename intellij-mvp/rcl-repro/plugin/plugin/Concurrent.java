package plugin;

import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicLong;

import lib.Fresh;
import lib.Task;

/** Many threads load the same bodies at the same time. */
public class Concurrent implements Task {
    @Override
    public String run() {
        int threads = 8;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        AtomicLong sum = new AtomicLong();
        Thread[] workers = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            workers[t] = new Thread(() -> {
                try {
                    barrier.await();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                long local = 0;
                for (int i = 0; i < 1000; i++) {
                    local += Fresh.m0(i) + Fresh.m1(i) + Fresh.m2(i) + Fresh.m3(i) + Fresh.m4(i) + Fresh.m5(i) + Fresh.m6(i) + Fresh.m7(i) + Fresh.m8(i) + Fresh.m9(i);
                }
                sum.addAndGet(local);
            });
            workers[t].start();
        }
        try {
            for (Thread worker : workers) {
                worker.join();
            }
        } catch (InterruptedException e) {
            return e.toString();
        }
        return "sum " + sum.get();
    }
}
