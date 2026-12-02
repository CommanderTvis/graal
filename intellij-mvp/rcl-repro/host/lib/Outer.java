package lib;

/** Nestmates that access each other's private members. */
public final class Outer {
    private final String secret = "outer secret";

    private String secret() {
        return secret;
    }

    public static String reveal() {
        return new Inner().peek(new Outer());
    }

    static final class Inner {
        private int peeks;

        String peek(Outer outer) {
            peeks++;
            return outer.secret() + " " + outer.secret.length() + " " + peeks;
        }
    }
}
