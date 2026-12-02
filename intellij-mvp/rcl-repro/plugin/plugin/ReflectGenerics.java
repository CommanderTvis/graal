package plugin;

import java.util.Map;

import lib.Bean;
import lib.Task;

public class ReflectGenerics implements Task {
    @Override
    public String run() {
        try {
            return Bean.class.getDeclaredMethod("generic", Map.class).toGenericString() + " " + Bean.class.getField("tags").getGenericType() + " " +
                            Bean.class.getGenericInterfaces()[0];
        } catch (ReflectiveOperationException e) {
            return e.toString();
        }
    }
}
