package dev.blackmarlin.mongo;

/**
 * One {@link Encrypt @Encrypt} field of a document, as its generated codec lists it.
 *
 * @param collection the collection
 * @param field      the stored field
 * @param index      its {@code <field>_idx} hash field, or null when it isn't searchable
 * @param bytes      whether the component is {@code byte[]} rather than {@code String}
 */
public record EncryptedField(String collection, String field, String index, boolean bytes) {

    /** The associated data values of this field are bound to: {@code collection.field}. */
    public String where() {
        return collection + "." + field;
    }
}
