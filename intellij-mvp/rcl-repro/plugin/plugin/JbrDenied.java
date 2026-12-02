package plugin;

import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;

import com.jetbrains.JBR;
import com.jetbrains.WindowDecorations;

import lib.Task;

/**
 * What a JVM does not let a plugin reach although the JBR API reaches it: the internals of the JBR API and the
 * targets of its proxies. The image must deny it the same way.
 */
public class JbrDenied implements Task {
    @Override
    public String run() {
        WindowDecorations decorations = JBR.getWindowDecorations();
        if (decorations == null) {
            return "JBR API unavailable: WindowDecorations";
        }
        StringBuilder result = new StringBuilder("denied");
        /* The backend of the JBR API, in a package of java.base that is not exported. */
        try {
            Method method = Class.forName("com.jetbrains.internal.jbrapi.JBRApi").getMethod("getInternalService", Class.class);
            result.append(" backend:").append(method.getName());
            method.invoke(null, Runnable.class);
            result.append(" invoked");
        } catch (ReflectiveOperationException | RuntimeException e) {
            result.append(" ").append(e.getClass().getSimpleName());
        }
        /* The target of the service, a private class of java.awt, which is not open. */
        try {
            MethodHandles.privateLookupIn(Class.forName("java.awt.Window$WindowDecorations"), MethodHandles.lookup());
            result.append(" lookup");
        } catch (ReflectiveOperationException | RuntimeException e) {
            result.append(" ").append(e.getClass().getSimpleName());
        }
        /* The target object that the proxy hands out, and its private method. */
        try {
            Object target = Class.forName("com.jetbrains.exported.JBRApiSupport$Proxy").getMethod("$getProxyTarget").invoke(decorations);
            result.append(" target:").append(target.getClass().getName());
            Method method = target.getClass().getDeclaredMethod("createCustomTitleBar");
            method.setAccessible(true);
            result.append(" opened");
        } catch (ReflectiveOperationException | RuntimeException e) {
            result.append(" ").append(e.getClass().getSimpleName());
        }
        return result.toString();
    }
}
