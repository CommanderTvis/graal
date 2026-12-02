package plugin;

import java.util.Map;
import java.util.TreeMap;

import com.jetbrains.JBR;
import com.jetbrains.WindowDecorations;

import lib.Task;

/**
 * The WindowDecorations service of the JBR API, used by a plugin without a window: the proxies that the JBR API
 * defines call private members of java.awt.Window's nested classes.
 */
public class JbrDecorations implements Task {
    @Override
    public String run() {
        if (!JBR.isAvailable()) {
            return "JBR API unavailable: " + JBR.getBootstrapException();
        }
        WindowDecorations decorations = JBR.getWindowDecorations();
        if (decorations == null) {
            return "JBR API unavailable: WindowDecorations";
        }
        WindowDecorations.CustomTitleBar titleBar = decorations.createCustomTitleBar();
        StringBuilder result = new StringBuilder("decorations");
        result.append(" hidden:").append(decorations.getClass().isHidden()).append(titleBar.getClass().isHidden());
        titleBar.setHeight(40.5f);
        titleBar.putProperty("controls.visible", false);
        titleBar.putProperties(Map.of("controls.dark", true, "controls.width", 3));
        result.append(" height:").append(titleBar.getHeight()).append(" properties:").append(new TreeMap<>(titleBar.getProperties()));
        result.append(" insets:").append(titleBar.getLeftInset()).append('/').append(titleBar.getRightInset());
        titleBar.forceHitTest(true);
        result.append(" window:").append(titleBar.getContainingWindow());
        try {
            titleBar.setHeight(-1);
            result.append(" negative height accepted");
        } catch (IllegalArgumentException e) {
            result.append(" ").append(e.getMessage());
        }
        result.append(" same:").append(decorations == JBR.getWindowDecorations());
        return result.toString();
    }
}
