package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The value a {@link Config} record component takes when nothing sets its key, written as it
 * would be in YAML: {@code @Default("10s") Duration timeout}. The build checks it converts.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.RECORD_COMPONENT, ElementType.PARAMETER, ElementType.FIELD, ElementType.METHOD})
public @interface Default {

    /**
     * The default, as config text.
     *
     * @return the text
     */
    String value();
}
