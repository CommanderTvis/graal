package plugin;

import com.jetbrains.JBR;
import com.jetbrains.ReproDesktop;

import lib.Task;

/** A service of the JBR API whose methods the registry binds to static methods of internal packages of java.desktop. */
public class JbrStatic implements Task {
    @Override
    public String run() {
        if (!JBR.isAvailable()) {
            return "JBR API unavailable: " + JBR.getBootstrapException();
        }
        ReproDesktop desktop = JBR.getReproDesktop();
        if (desktop == null) {
            return "repro".equals(JBR.getImplVersion()) ? "JBR API unavailable: ReproDesktop" :
                            "skip: ReproDesktop is not in the registry of this JDK, only in the one of jbr/patch.sh";
        }
        javax.swing.JPanel panel = new javax.swing.JPanel();
        return "static hidden:" + desktop.getClass().isHidden() + " local display:" + desktop.isLocalDisplay() + " container:" +
                        desktop.isInstanceOf(panel, "java.awt.Container") + " runnable:" + desktop.isInstanceOf(panel, "java.lang.Runnable");
    }
}
