package lib;

/** Exception handlers and stack traces of bodies from the class file. */
public final class Errors {
    public static String guard(Runnable action) {
        StringBuilder log = new StringBuilder();
        try {
            action.run();
            log.append("ran");
        } catch (IllegalStateException e) {
            log.append("caught ").append(e.getMessage());
        } finally {
            log.append(" finally");
        }
        return log.toString();
    }

    public static String where() {
        try {
            throw new UnsupportedOperationException("here");
        } catch (UnsupportedOperationException e) {
            StackTraceElement top = e.getStackTrace()[0];
            return top.getClassName() + "." + top.getMethodName() + ":" + top.getLineNumber();
        }
    }

    public static int divide(int a, int b) {
        return a / b;
    }
}
