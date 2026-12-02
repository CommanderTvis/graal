package lib;

import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Read only by reflection, never registered for it. */
@Inherited
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER, ElementType.CONSTRUCTOR})
public @interface Marker {
    String value();

    int level() default 1;

    Kind kind() default Kind.UNSEEN;

    Class<?> type() default Object.class;

    String[] names() default {};

    Kind[] kinds() default {};

    Class<?>[] types() default {};

    Note note() default @Note("default note");
}
