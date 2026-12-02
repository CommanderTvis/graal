package sun.awt;

import java.awt.peer.ComponentPeer;

import com.jetbrains.exported.JBRApi;

/**
 * Stands in on Linux for what the platform window peers of JBR provide to java.awt.Window through the private JBR API
 * registry: CPlatformWindow.updateCustomTitleBar on macOS and WFramePeer on Windows. Linux has no custom title bar.
 */
final class ReproTitleBarPeer {
    private static int updates;

    private ReproTitleBarPeer() {
    }

    @JBRApi.Provides("java.awt.Window.CustomTitleBarPeer#update")
    private static synchronized void updateCustomTitleBar(ComponentPeer peer) {
        updates++;
        // What the cases see, since they can read neither this class nor the fields of java.awt.Window.
        System.setProperty("repro.titleBar", "updates " + updates + ", peer " + (peer == null ? "none" : "present"));
    }
}
