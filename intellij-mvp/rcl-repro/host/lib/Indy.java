package lib;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

/** Never called in the image: lambdas, method references, string concatenation and handles. */
public final class Indy {
    record Pair(String left, int right) {
    }

    private static String shout(String value) {
        return value + "!";
    }

    public static String all(String prefix) throws Throwable {
        Function<String, String> lambda = value -> prefix + value;
        Function<String, String> reference = Indy::shout;
        Supplier<String> capture = () -> lambda.apply("x");
        MethodHandle handle = MethodHandles.lookup().findStatic(Indy.class, "shout", MethodType.methodType(String.class, String.class));
        String viaHandle = (String) handle.invokeExact("h");
        String concat = prefix + 1 + 'c' + 2.5;
        String kind = switch (prefix) {
            case "p" -> "pee";
            default -> "other";
        };
        Object pair = new Pair(prefix, 3);
        String pattern = pair instanceof Pair(String l, int r) ? l + r : "no";
        return String.join(",", List.of(capture.get(), reference.apply("r"), viaHandle, concat, kind, pair.toString(), pattern));
    }
}
