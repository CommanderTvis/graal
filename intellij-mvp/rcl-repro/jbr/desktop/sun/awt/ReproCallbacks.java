package sun.awt;

import com.jetbrains.exported.JBRApi;

/** Calls a callback of the client twice, for the ReproCallbacks service of the cases. */
final class ReproCallbacks {
    private ReproCallbacks() {
    }

    @JBRApi.Provides("ReproCallbacks#callBack")
    private static String callBack(ReproCallback callback, int n) {
        return "jdk(" + callback.call(n) + "," + callback.call(n + 1) + ")";
    }
}
