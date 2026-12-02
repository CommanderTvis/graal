package plugin;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.IntUnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** Loaded at run time only. Uses its own class hierarchy, lambdas, exceptions, and JDK collections and streams. */
public class Plugin {
    interface Shape {
        double area();

        default String describe() {
            return getClass().getSimpleName() + "[" + Math.round(area() * 100) + "]";
        }
    }

    record Circle(double radius) implements Shape {
        @Override
        public double area() {
            return Math.PI * radius * radius;
        }
    }

    record Rect(double width, double height) implements Shape {
        @Override
        public double area() {
            return width * height;
        }
    }

    static final class Counter {
        private long value;

        void add(long delta) {
            value += delta;
        }
    }

    static int collatz(int start) {
        int steps = 0;
        long n = start;
        while (n != 1) {
            n = (n & 1) == 0 ? n / 2 : 3 * n + 1;
            steps++;
        }
        return steps;
    }

    public static String run(int size) {
        Counter counter = new Counter();
        /* A hot loop, so that the just-in-time compiler gets to it. */
        for (int i = 1; i <= size; i++) {
            counter.add(collatz(i));
        }
        List<Shape> shapes = new ArrayList<>();
        for (int i = 1; i <= 50; i++) {
            shapes.add(i % 2 == 0 ? new Circle(i) : new Rect(i, i + 1));
        }
        Map<String, Long> byKind = shapes.stream().collect(Collectors.groupingBy(s -> s.getClass().getSimpleName(), TreeMap::new, Collectors.counting()));
        IntUnaryOperator square = x -> x * x;
        int squares = IntStream.rangeClosed(1, 100).map(square).sum();
        Map<Integer, String> names = new HashMap<>();
        for (Shape shape : shapes.subList(0, 3)) {
            names.put(names.size(), shape.describe());
        }
        String caught;
        try {
            Object o = shapes;
            caught = ((Map<?, ?>) o).toString();
        } catch (ClassCastException e) {
            caught = "CCE";
        }
        StringBuilder text = new StringBuilder();
        text.append(counter.value).append(' ').append(byKind).append(' ').append(squares).append(' ').append(names).append(' ').append(caught);
        text.append(' ').append(String.format("%.3f", shapes.stream().mapToDouble(Shape::area).sum()));
        return text.toString();
    }
}
