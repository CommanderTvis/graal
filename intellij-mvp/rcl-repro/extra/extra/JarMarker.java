package extra;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/** An annotation type that the image does not contain. */
@Retention(RetentionPolicy.RUNTIME)
public @interface JarMarker {
    String value();
}
