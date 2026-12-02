package lib;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/** Compiled into the image: creates nodes of a class named at run time. */
public final class Nodes {
    private Nodes() {
    }

    public static Node create(String className, String value) throws Throwable {
        /* The class literal puts NodeImpl into the image, which never instantiates it. */
        Class<?> type = className.equals(NodeImpl.class.getName()) ? NodeImpl.class : Class.forName(className);
        MethodHandle constructor = MethodHandles.lookup().findConstructor(type, MethodType.methodType(void.class, String.class));
        return (Node) constructor.invoke(value);
    }

    public static String describe(Node node) {
        return node.value() + " " + node.getClass().getSimpleName();
    }
}
