package dev.blackmarlin.mongo;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Stores a {@code String} or {@code byte[]} component of a {@link Document @Document} record
 * encrypted with AES-256-GCM, as a string, with the keys in {@code marlin.encryption} (see
 * {@link dev.blackmarlin.security.Encryptor}). The field's {@code collection.field} is bound to
 * the value, so one copied into another field or collection doesn't decrypt. The generated codec
 * encrypts and decrypts through the keys {@link Mongo} holds; generated code never holds a key.
 *
 * <p>Encrypted fields can't be compared, sorted or matched by a pattern. With
 * {@code searchable = true}, the document also stores a keyed hash in {@code <field>_idx}, so
 * exact-match finders ({@code findByTaxId}), {@code In} finders and the typed {@code eq} and
 * {@code in} work. The hash shows which documents share a value, so add it only to fields you
 * look up.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.RECORD_COMPONENT)
public @interface Encrypt {

    /**
     * Whether exact-match search works, through a {@code <field>_idx} hash.
     *
     * @return true to keep the hash
     */
    boolean searchable() default false;
}
