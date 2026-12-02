package plugin;

import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.SystemFlavorMap;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

import lib.Task;

/** Calls a method of a JDK class that the image has no code for through a method handle. */
public class JdkHandle implements Task {
    @Override
    public String run() {
        try {
            SystemFlavorMap map = (SystemFlavorMap) SystemFlavorMap.getDefaultFlavorMap();
            MethodHandle add = MethodHandles.publicLookup().findVirtual(SystemFlavorMap.class, "addFlavorForUnencodedNative", MethodType.methodType(void.class, String.class, DataFlavor.class));
            add.invokeExact(map, "REPRO_HANDLE", DataFlavor.stringFlavor);
            return "handle " + map.getFlavorsForNative("REPRO_HANDLE").size();
        } catch (Throwable e) {
            return e.toString();
        }
    }
}
