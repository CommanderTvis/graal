package plugin;

/** The loops of lib.Loops in a class that is loaded at run time, to compare the code. */
public final class PluginLoops {
    private int seed;

    public PluginLoops(int seed) {
        this.seed = seed;
    }

    private static int mix(int x) {
        return x * 31 + (x >>> 7);
    }

    public static int spin(int n) {
        int acc = 17;
        for (int i = 0; i < n; i++) {
            acc = mix(acc + i);
        }
        return acc;
    }

    /** Called once with a large count: only on-stack replacement can make it fast. */
    public static long longSpin(int n) {
        long acc = 0;
        for (int i = 0; i < n; i++) {
            acc += mix(i) & 0xff;
        }
        return acc;
    }

    public int step(int n) {
        for (int i = 0; i < n; i++) {
            seed = mix(seed + i);
        }
        return seed;
    }
}
