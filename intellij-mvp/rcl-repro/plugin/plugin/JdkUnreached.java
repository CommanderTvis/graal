package plugin;

import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.SystemFlavorMap;
import java.util.stream.Collectors;

import lib.Task;

/** Calls a method of a JDK class of the image that nothing in the image calls. */
public class JdkUnreached implements Task {
    @Override
    public String run() {
        SystemFlavorMap map = (SystemFlavorMap) SystemFlavorMap.getDefaultFlavorMap();
        map.addFlavorForUnencodedNative("REPRO_NATIVE", DataFlavor.stringFlavor);
        map.addFlavorForUnencodedNative("REPRO_NATIVE", DataFlavor.allHtmlFlavor);
        return "flavors " + map.getFlavorsForNative("REPRO_NATIVE").stream().map(DataFlavor::getMimeType).map(type -> type.replaceAll(";.*", "")).distinct()
                        .collect(Collectors.joining(","));
    }
}
