package plugin;

import java.lang.reflect.Field;
import java.util.Arrays;

import lib.Bean;
import lib.Task;

public class ReflectFields implements Task {
    @Override
    public String run() {
        try {
            String declared = String.join(",", Arrays.stream(Bean.class.getDeclaredFields()).map(Field::getName).sorted().toArray(String[]::new));
            Bean bean = new Bean("y");
            Field name = Bean.class.getDeclaredField("name");
            name.setAccessible(true);
            Object before = name.get(bean);
            name.set(bean, "z");
            Field created = Bean.class.getDeclaredField("created");
            created.setAccessible(true);
            Field tags = Bean.class.getField("tags");
            Object label = lib.Kind.class.getField("label").get(null);
            Object defaults = Bean.class.getField("DEFAULTS").get(null);
            lib.Kind.class.getField("label").set(null, "relabeled");
            return label + " " + lib.Kind.label + " " + defaults + " " + declared + " " + before + "->" + bean.name() + " created>0=" + (created.getInt(null) > 0) + " tags=" + tags.get(bean) + " public=" + Bean.class.getFields().length;
        } catch (ReflectiveOperationException e) {
            return e.toString();
        }
    }
}
