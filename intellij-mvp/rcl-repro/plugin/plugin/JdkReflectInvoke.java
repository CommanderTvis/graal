package plugin;

import java.awt.Font;
import java.awt.FontMetrics;

import javax.swing.JComponent;

import lib.Task;

/** Makes the image call a JDK method through reflection that the image did not register. */
public class JdkReflectInvoke implements Task {
    /** Metrics that need no fonts of the system. */
    static final class FixedMetrics extends FontMetrics {
        FixedMetrics() {
            super(new Font(Font.DIALOG, Font.PLAIN, 12));
        }

        @Override
        public int stringWidth(String text) {
            return 7 * text.length();
        }
    }

    @Override
    public String run() {
        try {
            return "width " + lib.Desktop.stringWidth(new JComponent() {
            }, new FixedMetrics(), "hello") + " " + lib.Desktop.stringWidth(null, new FixedMetrics(), "");
        } catch (ReflectiveOperationException e) {
            return e.toString();
        }
    }
}
