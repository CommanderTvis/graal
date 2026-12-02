package plugin;

import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.SystemFlavorMap;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;

import lib.Task;

/** Looks up and calls a method of a JDK class of the image that the image neither registered nor compiled. */
public class JdkReflectLookup implements Task {
    @Override
    public String run() {
        try {
            SystemFlavorMap map = (SystemFlavorMap) SystemFlavorMap.getDefaultFlavorMap();
            Method add = SystemFlavorMap.class.getMethod("addFlavorForUnencodedNative", String.class, DataFlavor.class);
            add.invoke(map, "REPRO_REFLECT", DataFlavor.stringFlavor);
            long publicMethods = Arrays.stream(SystemFlavorMap.class.getDeclaredMethods()).filter(m -> Modifier.isPublic(m.getModifiers())).count();
            return "lookup " + map.getFlavorsForNative("REPRO_REFLECT").size() + " public=" + publicMethods;
        } catch (ReflectiveOperationException e) {
            return e.toString();
        }
    }
}
