package plugin;

import java.awt.Dialog;
import java.awt.Frame;
import java.awt.GraphicsEnvironment;

import com.jetbrains.JBR;
import com.jetbrains.WindowDecorations;

import lib.Task;

/**
 * A custom title bar on a frame and a dialog, which reaches the platform window peer through the internal service of
 * java.awt.Window. Needs a display: run.sh runs it headless, and so skips it, unless on macOS or with DISPLAY set.
 */
public class JbrWindow implements Task {
    @Override
    public String run() {
        if (!JBR.isAvailable() || JBR.getWindowDecorations() == null) {
            return "JBR API unavailable: " + JBR.getBootstrapException();
        }
        if (GraphicsEnvironment.isHeadless()) {
            return "skip: needs a display";
        }
        WindowDecorations decorations = JBR.getWindowDecorations();
        Frame frame = new Frame("title bar");
        Dialog dialog = new Dialog(frame, "dialog");
        try {
            WindowDecorations.CustomTitleBar titleBar = decorations.createCustomTitleBar();
            titleBar.setHeight(32);
            decorations.setCustomTitleBar(frame, titleBar);
            StringBuilder result = new StringBuilder("window");
            result.append(" frame:").append(titleBar.getContainingWindow() == frame).append(" ").append(System.getProperty("repro.titleBar"));
            frame.addNotify();
            titleBar.putProperty("controls.visible", false);
            result.append(", after addNotify ").append(System.getProperty("repro.titleBar"));
            decorations.setCustomTitleBar(dialog, titleBar);
            result.append(", dialog:").append(titleBar.getContainingWindow() == dialog).append(" ").append(System.getProperty("repro.titleBar"));
            return result.toString();
        } finally {
            dialog.dispose();
            frame.dispose();
        }
    }
}
