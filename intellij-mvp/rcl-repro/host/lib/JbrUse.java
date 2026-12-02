package lib;

import com.jetbrains.JBR;
import com.jetbrains.ReproDesktop;
import com.jetbrains.WindowDecorations;

/** Code of the image that uses the JBR API, as the IDE does in IdeFrameDecorator. */
public final class JbrUse {
    private JbrUse() {
    }

    public static String describe() {
        if (!JBR.isAvailable()) {
            return "JBR API unavailable: " + JBR.getBootstrapException();
        }
        WindowDecorations decorations = JBR.getWindowDecorations();
        if (decorations == null) {
            return "JBR API unavailable: WindowDecorations";
        }
        WindowDecorations.CustomTitleBar titleBar = decorations.createCustomTitleBar();
        titleBar.setHeight(28);
        String result = "JBR " + JBR.getImplVersion() + ", title bar " + titleBar.getHeight() + ", hidden proxies " + decorations.getClass().isHidden() + " " +
                        titleBar.getClass().isHidden();
        /* Only the registry of jbr/patch.sh has this service, the registry of a JDK with the JBR API built in has not. */
        ReproDesktop desktop = JBR.getReproDesktop();
        if (desktop == null && "repro".equals(JBR.getImplVersion())) {
            return "JBR API unavailable: ReproDesktop";
        }
        return desktop == null ? result : result + ", local display " + desktop.isLocalDisplay() + " " + desktop.getClass().isHidden();
    }
}
