package lib;

/** Synchronized methods that only loaded code calls. */
public final class Counter {
    private static int total;
    private int count;

    public synchronized void inc() {
        count++;
    }

    public synchronized int get() {
        return count;
    }

    public static synchronized void incTotal() {
        total++;
    }

    public static synchronized int total() {
        return total;
    }

    public boolean holds() {
        synchronized (this) {
            return Thread.holdsLock(this);
        }
    }
}
