package plugin;

import java.util.ArrayList;
import java.util.List;
import java.util.ServiceLoader;

import lib.Service;
import lib.Task;

public class ReflectService implements Task {
    @Override
    public String run() {
        List<String> names = new ArrayList<>();
        for (Service service : ServiceLoader.load(Service.class, Task.class.getClassLoader())) {
            names.add(service.name());
        }
        return "services " + names;
    }
}
