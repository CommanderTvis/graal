package lib;

public abstract class Base implements Task {
    protected final int arity;

    protected Base(int arity) {
        this.arity = arity;
    }

    public final int arity() {
        return arity;
    }
}
