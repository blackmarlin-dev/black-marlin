package dev.blackmarlin.validation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Accepts an uploaded file, or each file in a {@code List<Upload>}, only if its type matches
 * one of these, such as {@code image/png} or {@code image/*}.
 *
 * <p>The type is read from the file's first bytes, not from what the client claims. A page that
 * says it's a PNG but starts like HTML is {@code text/html}, and fails {@code image/*}. Types
 * without a signature, such as CSV, come from the file name's extension. A failing request gets
 * 400 with the field's error, like other validation.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.RECORD_COMPONENT)
public @interface ContentType {

    /** Accepted types: {@code type/subtype} or {@code type/*}. */
    String[] value();

    /** Replaces the default message. */
    String message() default "";
}
