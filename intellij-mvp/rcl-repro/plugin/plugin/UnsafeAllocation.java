package plugin;

import lib.Node;
import lib.Nodes;
import lib.Task;

/** A class of the image that the image never instantiates, created by compiled code through a method handle. */
public class UnsafeAllocation implements Task {
    @Override
    public String run() {
        try {
            Node node = Nodes.create("lib.NodeImpl", "x");
            StringBuilder garbage = new StringBuilder();
            for (int i = 0; i < 200_000; i++) {
                garbage.append(i % 10);
                if (garbage.length() > 10_000) {
                    garbage.setLength(0);
                }
            }
            System.gc();
            return "allocated " + node.value() + " / " + Nodes.describe(node);
        } catch (Throwable e) {
            return e.toString();
        }
    }
}
