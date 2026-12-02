package lib;

/** Implements a method of an interface that the image calls, and nothing in the image extends it. */
public abstract class Runner implements Task {
    @Override
    public String run() {
        return "run by " + name();
    }

    protected abstract String name();

    public static Class<?> type() {
        return Runner.class;
    }
}
