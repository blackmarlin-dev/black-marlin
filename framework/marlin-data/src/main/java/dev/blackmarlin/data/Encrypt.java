package dev.blackmarlin.data;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Stores the component encrypted with AES-256-GCM, in a {@code bytea} column, with the keys in
 * {@code marlin.data.encryption} (see {@link Encryption}). Works on {@code String},
 * {@code byte[]} and {@link Json @Json} components. A value copied into another column or table
 * doesn't decrypt.
 *
 * <p>Encrypted components can't be compared, sorted or used in ranges. With
 * {@code searchable = true}, exact-match finders ({@code findByTaxId}) and {@code eq} work
 * through a blind index: a second {@code bytea} column holding an HMAC of the value, which shows
 * which rows share a value.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.RECORD_COMPONENT)
public @interface Encrypt {

    /**
     * Whether exact-match search works, through an index column.
     *
     * @return true to keep a blind index
     */
    boolean searchable() default false;

    /**
     * The index column; default the column's name plus {@code _index}.
     *
     * @return the column name
     */
    String index() default "";
}
