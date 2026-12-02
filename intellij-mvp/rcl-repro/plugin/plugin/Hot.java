package plugin;

import java.util.ArrayList;
import java.util.List;

import lib.Api;
import lib.Task;

/** A hot loop of a loaded class, with calls to itself, the image, and the JDK. */
public class Hot implements Task {
    private static int mix(int x) {
        return x * 31 + (x >>> 7);
    }

    private static int round() {
        List<String> names = new ArrayList<>();
        int acc = Api.get().name().length();
        for (int i = 0; i < 200_000; i++) {
            acc = mix(acc + i);
            if ((i & 1023) == 0) {
                names.add(Integer.toString(acc));
            }
        }
        return acc + names.size();
    }

    @Override
    public String run() {
        StringBuilder times = new StringBuilder();
        int result = 0;
        for (int r = 0; r < 60; r++) {
            long start = System.nanoTime();
            result = round();
            long micros = (System.nanoTime() - start) / 1000;
            if (r < 4 || r % 10 == 9) {
                times.append(' ').append(r).append(':').append(micros).append("us");
            }
        }
        return "result " + result + times;
    }
}
