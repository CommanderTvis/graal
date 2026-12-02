package lib;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** The image uses it, but registers nothing of it for reflection. */
@Marker(value = "bean", level = 3, kind = Kind.SEEN, type = String.class, names = {"a", "b"}, kinds = {Kind.UNSEEN, Kind.SEEN}, types = {int[].class, Bean.class}, note = @Note("nested"))
@extra.JarMarker("only in the jar")
public class Bean implements Comparable<Bean> {
    @Marker("field") private String name;
    private static int created;
    public List<String> tags = new ArrayList<>();
    protected Map<String, Integer> counts;
    public static final List<String> DEFAULTS = List.of("d");

    public Bean() {
        this("default");
    }

    @Marker("constructor")
    public Bean(String name) {
        this.name = name;
        created++;
    }

    public String name() {
        return name;
    }

    @Marker("method")
    private String secret(@Marker("param") String prefix, int times) {
        return prefix.repeat(times) + name;
    }

    public static int created() {
        return created;
    }

    public <E extends Number> List<E> generic(Map<String, E> map) {
        return new ArrayList<>(map.values());
    }

    public int hidden() {
        return name.length() * 7;
    }

    @Override
    public int compareTo(Bean other) {
        return name.compareTo(other.name);
    }
}
