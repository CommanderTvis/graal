package plugin;

import java.awt.datatransfer.SystemFlavorMap;
import java.lang.reflect.Method;

import lib.Task;

/**
 * Reflection over JDK members that a JVM does not let the plugin use: the image must deny it the same
 * way, also where it reads the members from the class file.
 */
public class JdkReflectDenied implements Task {
    @Override
    public String run() {
        StringBuilder result = new StringBuilder("denied");
        /* A private method of an exported package that is not open. */
        try {
            Method method = SystemFlavorMap.class.getDeclaredMethod("getNativeToFlavor");
            result.append(" private:").append(method.getName());
            method.setAccessible(true);
            result.append(" opened");
        } catch (ReflectiveOperationException | RuntimeException e) {
            result.append(" ").append(e.getClass().getSimpleName());
        }
        /* A public method of a package that java.desktop does not export, of a class that the image contains. */
        try {
            Class<?> type = Class.forName("sun.awt.AppContext");
            Method method = type.getMethod("getAppContext");
            result.append(" unexported:").append(method.getName());
            method.invoke(null);
            result.append(" invoked");
        } catch (ReflectiveOperationException | RuntimeException e) {
            result.append(" ").append(e.getClass().getSimpleName());
        }
        return result.toString();
    }
}
