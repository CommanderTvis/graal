package lib;

import java.awt.FontMetrics;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.FlavorMap;
import java.awt.datatransfer.SystemFlavorMap;
import java.lang.reflect.Method;

import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.table.TableRowSorter;
import javax.swing.table.TableStringConverter;

/**
 * Swing and data transfer in the image, as the IDE uses them. The image has these JDK classes, but
 * not every method of them: a plugin may call the others.
 */
public final class Desktop {
    private Desktop() {
    }

    /** What the image itself does with the classes. */
    public static String use() {
        FlavorMap map = SystemFlavorMap.getDefaultFlavorMap();
        String natives = String.valueOf(map.getNativesForFlavors(new DataFlavor[]{DataFlavor.stringFlavor}).isEmpty());
        return "desktop " + map.getClass().getSimpleName() + " " + natives + " " + new JLabel("l").getText();
    }

    /**
     * Compiled code that reads a private field of a JDK class, which only a method that the image does
     * not call writes.
     */
    public static TableStringConverter stringConverter(TableRowSorter<?> sorter) {
        return sorter.getStringConverter();
    }

    /**
     * Measures text with the method of the JDK, through reflection, like a utility of the IDE. The
     * image registers the methods of the class for queries only, as traced metadata does, and not for
     * the call.
     */
    public static int stringWidth(JComponent component, FontMetrics metrics, String text) throws ReflectiveOperationException {
        return (Integer) invoke("sun.swing.SwingUtilities2", "stringWidth", new Class<?>[]{JComponent.class, FontMetrics.class, String.class}, component, metrics, text);
    }

    /** Calls a public static method that is named at run time, like the reflection helpers of the IDE. */
    public static Object invoke(String className, String methodName, Class<?>[] parameterTypes, Object... arguments) throws ReflectiveOperationException {
        Method method = Class.forName(className).getMethod(methodName, parameterTypes);
        return method.invoke(null, arguments);
    }
}
