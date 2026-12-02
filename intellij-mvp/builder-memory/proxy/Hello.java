import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;

/** The program of the proxy image: prints a line, then loads and runs classes that the image builder never saw. */
public class Hello {
    public static void main(String[] args) throws Exception {
        System.out.println("Hello, world");
        if (args.length == 0) {
            return;
        }
        URL[] urls = {Path.of(args[0]).toUri().toURL()};
        try (URLClassLoader loader = new URLClassLoader(urls, Hello.class.getClassLoader())) {
            Class<?> plugin = loader.loadClass("plugin.Plugin");
            Method run = plugin.getMethod("run", int.class);
            for (int round = 0; round < 3; round++) {
                System.out.println("plugin round " + round + ": " + run.invoke(null, 20000));
            }
            System.out.println("loader: " + (plugin.getClassLoader() == loader) + ", " + plugin.getName());
        }
    }
}
