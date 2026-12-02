package lib;

import java.io.Serializable;

public class Point implements Serializable {
    private static final long serialVersionUID = 1L;
    private final int x;
    private final int y;
    private transient String cache;

    public Point(int x, int y) {
        this.x = x;
        this.y = y;
    }

    @Override
    public String toString() {
        return "(" + x + "," + y + ")";
    }
}
