import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;

import lib.Api;
import lib.Base;
import lib.Greeter;
import lib.Hollow;
import lib.Plain;
import lib.Task;

public class Main {
    static final class Builtin extends Base {
        Builtin(int arity) {
            super(arity);
        }

        @Override
        public String run() {
            return Api.get().name() + arity();
        }
    }

    /**
     * Classes that the image contains without using most of their methods, so that loaded code runs
     * the bodies of those methods from the class files.
     */
    static final Class<?>[] IMAGE_TYPES = {lib.Loops.class, lib.Circle.class, lib.NamerB.class, lib.Polite.class, lib.ListenerBase.class, lib.Indy.class, lib.Errors.class,
                    lib.Counter.class, lib.Switches.class, lib.Asserts.class, lib.Util.class, lib.Outer.class, lib.Fresh.class, lib.JbrCallback.class};

    /**
     * With -Dsmaps=true, prints the mappings of the executable and their private dirty memory, from
     * /proc/self/smaps on Linux.
     */
    static void printMemory(String when) throws java.io.IOException {
        if (!Boolean.getBoolean("smaps")) {
            return;
        }
        String executable = ProcessHandle.current().info().command().orElse("?");
        int mappings = 0;
        long dirtyKB = 0;
        boolean inExecutable = false;
        for (String line : java.nio.file.Files.readAllLines(Path.of("/proc/self/smaps"))) {
            if (line.matches("^[0-9a-f]+-[0-9a-f]+ .*")) {
                inExecutable = line.endsWith(executable);
                if (inExecutable) {
                    mappings++;
                }
            } else if (inExecutable && line.startsWith("Private_Dirty:")) {
                dirtyKB += Long.parseLong(line.replaceAll("[^0-9]", ""));
            }
        }
        System.out.println("smaps " + when + ": " + mappings + " mappings of the executable, " + dirtyKB + " kB private dirty");
    }

    public static void main(String[] args) throws Throwable {
        System.out.println("built in: " + new Builtin(args.length).run() + " " + lib.Kind.SEEN);
        Plain plain = new Plain();
        System.out.println("built in: " + new lib.Bean("b").name() + " " + new lib.Point(1, 2) + " " + lib.ImageService.type().getSimpleName() + " " + lib.Registered.describe());
        System.out.println("built in: " + plain.tag() + " " + plain.hello() + " " + Hollow.describe(null) + " " + lib.Registry.instance().known() + " " + lib.Runner.type().getSimpleName());
        System.out.println("built in: " + lib.Shapes.describe(new lib.Square()) + " " + lib.Namers.call(new lib.NamerA()) + " " + lib.Courtesies.ask(new lib.CourtesyA()) + " " +
                        lib.Bus.fire(new lib.ListenerA()) + " " + lib.Lazy.class.getSimpleName() + " " + IMAGE_TYPES.length);
        if (Boolean.getBoolean("nodes")) {
            System.out.println(lib.Nodes.describe(lib.Nodes.create(System.getProperty("nodes.class"), "main")));
        }
        if (Boolean.getBoolean("desktop")) {
            System.out.println(lib.Desktop.use() + " " + lib.Desktop.stringWidth(null, null, "") + " " + lib.Desktop.stringConverter(new javax.swing.table.TableRowSorter<>()));
        }
        if (Boolean.getBoolean("jbr")) {
            System.out.println(lib.JbrUse.describe());
        }
        if (Boolean.getBoolean("describe")) {
            System.out.println(lib.Reflect.describe("lib.Bean"));
        }
        if (Boolean.getBoolean("probe")) {
            System.out.println("main loader " + Main.class.getClassLoader() + ", system " + ClassLoader.getSystemClassLoader() + ", cp " + System.getProperty("java.class.path"));
            System.out.println(ClassLoader.getSystemClassLoader().loadClass("extra.Absent"));
        }
        try (URLClassLoader loader = new URLClassLoader(new URL[]{Path.of(args[0]).toUri().toURL()}, Main.class.getClassLoader())) {
            printMemory("before loading");
            Task task = (Task) loader.loadClass(args[1]).getDeclaredConstructor().newInstance();
            printMemory("after loading");
            System.out.println("loaded: " + task.run());
        }
    }
}
