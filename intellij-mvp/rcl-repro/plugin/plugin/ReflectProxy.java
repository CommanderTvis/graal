package plugin;

import java.lang.reflect.Proxy;

import lib.Registrar;
import lib.Task;

public class ReflectProxy implements Task {
    @Override
    public String run() {
        Registrar registrar = (Registrar) Proxy.newProxyInstance(Task.class.getClassLoader(), new Class<?>[]{Registrar.class},
                        (proxy, method, args) -> method.getName() + (args == null ? "" : "(" + args[0] + ")"));
        return "proxy " + registrar.known() + " " + registrar.unused("n");
    }
}
