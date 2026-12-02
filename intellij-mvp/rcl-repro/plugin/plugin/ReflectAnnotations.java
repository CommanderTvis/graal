package plugin;

import java.lang.reflect.Method;
import java.util.Arrays;

import lib.Bean;
import lib.Marker;
import lib.Task;

public class ReflectAnnotations implements Task {
    @Override
    public String run() {
        try {
            Marker onClass = Bean.class.getAnnotation(Marker.class);
            Marker onField = Bean.class.getDeclaredField("name").getAnnotation(Marker.class);
            Method secret = Bean.class.getDeclaredMethod("secret", String.class, int.class);
            Marker onMethod = secret.getAnnotation(Marker.class);
            Marker onParameter = (Marker) secret.getParameterAnnotations()[0][0];
            Marker onConstructor = Bean.class.getConstructor(String.class).getAnnotation(Marker.class);
            Object level = Marker.class.getDeclaredMethod("level").getDefaultValue();
            String jar = String.valueOf(Bean.class.getAnnotation(extra.JarMarker.class));
            return jar + " " + Arrays.toString(onClass.kinds()) + " " + Arrays.toString(onClass.types()) + " " + onClass.note().value() + " " + onClass.value() + "/" + onClass.level() + "/" + onClass.kind() + "/" + onClass.type().getSimpleName() + "/" + Arrays.toString(onClass.names()) + " " +
                            onField.value() + " " + onMethod.value() + "/" + onMethod.level() + " " + onParameter.value() + " " + onConstructor.value() + " default=" + level;
        } catch (ReflectiveOperationException e) {
            return e.toString();
        } catch (NullPointerException e) {
            return "missing annotation: " + e;
        }
    }
}
