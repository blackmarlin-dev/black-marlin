package dev.blackmarlin.mongo;

import org.bson.BsonReader;
import org.bson.BsonWriter;
import org.bson.codecs.Codec;
import org.bson.codecs.DecoderContext;
import org.bson.codecs.DocumentCodec;
import org.bson.codecs.EncoderContext;

/**
 * A generated, readable mapping between a record and BSON. The same mapping is used by the
 * repository and the driver's codec registry.
 */
public interface DocumentMapper<T> extends Codec<T> {
    org.bson.Document toDocument(T value);
    T fromDocument(org.bson.Document document);

    /** Resolve MongoDB references into the generated record constructor. */
    default T fromDocument(org.bson.Document document, java.util.Map<String, Object> references) {
        return fromDocument(document);
    }

    /** An {@code _id} as MongoDB stores it, as the record's @Id type: a UUID from its string, say. */
    default Object id(Object stored) {
        return stored;
    }

    /** The record's {@link Encrypt @Encrypt} fields, in component order. */
    default java.util.List<EncryptedField> encrypted() { return java.util.List.of(); }

    /** References declared on this record, in component order. */
    default java.util.List<ReferenceSpec> references() { return java.util.List.of(); }

    /** Generated mappers call the record's generated validator when it has constraints. */
    default T checked(T value) {
        return java.util.Objects.requireNonNull(value, "A document is required.");
    }

    @Override
    default void encode(BsonWriter writer, T value, EncoderContext context) {
        new DocumentCodec().encode(writer, toDocument(value), context);
    }

    @Override
    default T decode(BsonReader reader, DecoderContext context) {
        return fromDocument(new DocumentCodec().decode(reader, context));
    }
}
