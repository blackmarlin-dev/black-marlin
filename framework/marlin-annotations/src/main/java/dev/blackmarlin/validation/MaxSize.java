package dev.blackmarlin.validation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Limits the size of an uploaded file, or of each file in a {@code List<Upload>}. Write it as
 * {@code 512KB}, {@code 5MB} or {@code 2GB}; units are binary.
 *
 * <p>Goes on an {@code Upload} component of a {@code @Form} record. The limit is applied while
 * the file arrives, so an oversized file is refused with 413 before it's stored. It replaces
 * {@code marlin.uploads.max-file-size} for this field, higher or lower, and the request size
 * limit grows to fit.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.RECORD_COMPONENT)
public @interface MaxSize {

    /** The largest file, such as {@code "5MB"}. */
    String value();

    /** Replaces the default message. */
    String message() default "";
}
