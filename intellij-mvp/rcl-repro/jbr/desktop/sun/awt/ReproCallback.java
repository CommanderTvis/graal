package sun.awt;

import com.jetbrains.exported.JBRApi;

/** A callback that the client implements and the JDK calls, as the listeners of some JBR services are. */
@JBRApi.Provided("ReproCallbacks.Callback")
interface ReproCallback {
    String call(int n);
}
