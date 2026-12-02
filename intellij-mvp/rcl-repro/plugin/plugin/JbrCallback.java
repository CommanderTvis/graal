package plugin;

import com.jetbrains.JBR;
import com.jetbrains.ReproCallbacks;

import lib.Task;

/** Objects of the plugin and of the image passed into the JDK through the JBR API, which calls them back. */
public class JbrCallback implements Task {
    static final class PluginCallback implements ReproCallbacks.Callback {
        @Override
        public String call(int n) {
            return "plugin" + n;
        }
    }

    @Override
    public String run() {
        if (!JBR.isAvailable()) {
            return "JBR API unavailable: " + JBR.getBootstrapException();
        }
        ReproCallbacks callbacks = JBR.getReproCallbacks();
        if (callbacks == null) {
            return "repro".equals(JBR.getImplVersion()) ? "JBR API unavailable: ReproCallbacks" :
                            "skip: ReproCallbacks is not in the registry of this JDK, only in the one of jbr/patch.sh";
        }
        return "callback hidden:" + callbacks.getClass().isHidden() + " " + callbacks.callBack(new PluginCallback(), 1) + " " +
                        callbacks.callBack(new lib.JbrCallback(), 3);
    }
}
