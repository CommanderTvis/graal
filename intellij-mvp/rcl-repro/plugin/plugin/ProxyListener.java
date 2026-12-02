package plugin;

import java.lang.invoke.MethodHandles;
import java.lang.reflect.Proxy;

import lib.Bus;
import lib.Listener;
import lib.ListenerBase;
import lib.Task;

/** Compiled image code calls an interface method on a proxy and on classes defined at run time. */
public class ProxyListener implements Task {
    static class Inherits extends ListenerBase {
        @Override
        protected String prefix() {
            return "inherits";
        }
    }

    @Override
    public String run() {
        int[] calls = new int[1];
        Listener proxy = (Listener) Proxy.newProxyInstance(Listener.class.getClassLoader(), new Class<?>[]{Listener.class}, (self, method, args) -> {
            calls[0]++;
            return method.getName().equals("state") ? "proxy " + calls[0] : null;
        });
        /*
         * Like the message bus of IntelliJ IDEA: the handler forwards each call to the subscribers
         * through method handles of the interface methods.
         */
        Listener target = new lib.ListenerA();
        Listener loaderProxy = (Listener) Proxy.newProxyInstance(ProxyListener.class.getClassLoader(), new Class<?>[]{Listener.class, Runnable.class},
                        (self, method, args) -> method.getDeclaringClass() == Listener.class
                                        ? MethodHandles.publicLookup().unreflect(method).bindTo(target).invokeWithArguments(args == null ? new Object[0] : args)
                                        : null);
        return Bus.fire(proxy) + " " + Bus.fire(loaderProxy) + " " + Bus.fire(new Inherits()) + " " + Bus.fire(new Inherits() {
            @Override
            public String state() {
                return "anon " + super.state();
            }
        });
    }
}
