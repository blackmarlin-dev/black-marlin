package dev.blackmarlin.mongo;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.Updates;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.security.EncryptionException;
import dev.blackmarlin.security.Encryptor;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.function.Supplier;
import org.bson.BsonDocument;
import org.bson.Document;
import org.bson.codecs.configuration.CodecRegistry;
import org.bson.conversions.Bson;
import org.bson.types.Binary;

/**
 * {@link Encrypt @Encrypt} fields: what generated codecs call to encrypt, decrypt and hash, and
 * batch helpers for migrations. The keys are the {@link Mongo}'s, bound while a generated
 * repository, a change listener or a migration runs, so generated code never holds a key.
 *
 * <p>Values are the {@link Encryptor}'s format in base64, bound to {@code collection.field}; a
 * searchable field's {@code <field>_idx} holds its keyed hash in base64.
 */
public final class MongoEncryption {

    /** The keys bound for the code running on this thread; {@code keys} is null when none are set. */
    private record Keys(Encryptor keys) {
    }

    private static final ScopedValue<Keys> CURRENT = ScopedValue.newInstance();
    private static final int BATCH = 500;

    private MongoEncryption() {
    }

    /** Runs {@code work} with {@code keys} bound, for {@link Mongo#withKeys}. */
    static <R> R with(Encryptor keys, Supplier<R> work) {
        return ScopedValue.where(CURRENT, new Keys(keys)).call(work::get);
    }

    // ---------------------------------------------------------------- generated codecs

    /** The stored form of a {@code String} component, or null. */
    public static String encrypt(String value, String where) {
        return value == null ? null : keys(where).encrypt(value, where);
    }

    /** The stored form of a {@code byte[]} component, or null. */
    public static String encrypt(byte[] value, String where) {
        return value == null ? null : Base64.getEncoder().encodeToString(keys(where).encrypt(value, where));
    }

    /** The keyed hash of a {@code String} component for its {@code <field>_idx}, or null. */
    public static String index(String value, String where) {
        return value == null ? null : keys(where).index(value, where);
    }

    /** The keyed hash of a {@code byte[]} component for its {@code <field>_idx}, or null. */
    public static String index(byte[] value, String where) {
        return value == null ? null : Base64.getEncoder().encodeToString(keys(where).index(value, where));
    }

    /** A {@code String} component from its stored form. */
    public static String decryptString(Object stored, String where) {
        return stored == null ? null : new String(decrypt(stored, where), StandardCharsets.UTF_8);
    }

    /** A {@code byte[]} component from its stored form. */
    public static byte[] decryptBytes(Object stored, String where) {
        return stored == null ? null : decrypt(stored, where);
    }

    private static byte[] decrypt(Object stored, String where) {
        Encryptor keys = keys(where);
        if (!(stored instanceof String text)) {
            throw plain(where, stored);
        }
        byte[] sealed;
        try {
            sealed = Base64.getDecoder().decode(text);
        } catch (IllegalArgumentException e) {
            throw plain(where, stored);
        }
        if (!Encryptor.isEncrypted(sealed)) {
            throw plain(where, stored);
        }
        try {
            return keys.decrypt(sealed, where);
        } catch (EncryptionException e) {
            throw new EncryptionException(e.getMessage().replace("copied from another field", "copied from another field or"
                + " collection"), e.getCause());
        }
    }

    private static EncryptionException plain(String where, Object stored) {
        String[] parts = where.split("\\.", 2);
        return new EncryptionException("A value of " + where + " isn't encrypted (it's a "
            + (stored == null ? "null" : stored.getClass().getSimpleName()) + "). If the field held plain values before"
            + " @Encrypt, encrypt them with a migration: `marlin g mongo-migration encrypt-" + parts[0] + " --encrypt " + where
            + "`.", null);
    }

    /**
     * A filter matching documents whose searchable field equals {@code value}, by its hash. The
     * hash is computed when a repository runs the query, with the {@code Mongo}'s keys.
     *
     * @param indexField the {@code <field>_idx} field
     * @param value      the plain value, a {@code String} or {@code byte[]}; null matches a null field
     * @param where      the field's {@code collection.field}
     * @return the filter
     */
    public static Bson matches(String indexField, Object value, String where) {
        return new Match(indexField, java.util.Collections.singletonList(value), where, false);
    }

    /** {@link #matches}, for any of {@code values}. */
    public static Bson matchesAny(String indexField, Collection<?> values, String where) {
        return new Match(indexField, List.copyOf(values), where, true);
    }

    private record Match(String indexField, List<Object> values, String where, boolean any) implements Bson {
        @Override
        public <D> BsonDocument toBsonDocument(Class<D> documentClass, CodecRegistry registry) {
            List<String> hashes = new ArrayList<>(values.size());
            for (Object value : values) {
                hashes.add(switch (value) {
                    case null -> null;
                    case String text -> index(text, where);
                    case byte[] bytes -> index(bytes, where);
                    default -> throw new IllegalArgumentException(where + " is compared with a "
                        + value.getClass().getName() + "; pass a String or byte[].");
                });
            }
            Bson filter = any ? Filters.in(indexField, hashes) : Filters.eq(indexField, hashes.getFirst());
            return filter.toBsonDocument(documentClass, registry);
        }
    }

    // ---------------------------------------------------------------- migrations

    /**
     * Encrypts the plain values of an {@code @Encrypt} field, in batches by {@code _id}, and
     * writes their hashes when it's searchable. Values that already decrypt are left as they
     * are, so it's safe to run again. Call it from a {@link Migration @Migration}, which runs with
     * the app's keys; {@code marlin g mongo-migration --encrypt} writes one.
     *
     * @param collection the collection
     * @param field      the stored field
     * @param searchable whether to write {@code <field>_idx}
     * @return how many values were encrypted
     */
    public static long encryptExisting(MongoCollection<Document> collection, String field, boolean searchable) {
        String where = collection.getNamespace().getCollectionName() + "." + field;
        Encryptor keys = keys(where);
        return eachDocument(collection, field, (id, stored) -> {
            if (stored instanceof String text && decrypts(keys, text, where)) {
                return 0;
            }
            byte[] plain = switch (stored) {
                case String text -> text.getBytes(StandardCharsets.UTF_8);
                case Binary binary -> binary.getData();
                case byte[] bytes -> bytes;
                default -> throw new IllegalStateException(where + " holds a " + stored.getClass().getSimpleName()
                    + " in document " + id + "; @Encrypt takes String or byte[]. Fix that document, then run the migration again.");
            };
            Bson set = Updates.set(field, Base64.getEncoder().encodeToString(keys.encrypt(plain, where)));
            if (searchable) {
                set = Updates.combine(set, Updates.set(field + "_idx", Base64.getEncoder().encodeToString(keys.index(plain, where))));
            }
            return collection.updateOne(Filters.and(Filters.eq("_id", id), Filters.eq(field, stored)), set).getModifiedCount();
        });
    }

    /**
     * Moves the values of an {@code @Encrypt} field that another key wrote to the primary key, in
     * batches by {@code _id}. Run it after making a new key primary; when it returns 0, the old
     * key can go. Runs with the app's keys in a {@link Migration @Migration}, or inside
     * {@link Mongo#withKeys}.
     *
     * @param collection the collection
     * @param field      the stored field
     * @return how many values were rewritten
     */
    public static long reencrypt(MongoCollection<Document> collection, String field) {
        String where = collection.getNamespace().getCollectionName() + "." + field;
        Encryptor keys = keys(where);
        return eachDocument(collection, field, (id, stored) -> {
            byte[] sealed = sealed(stored, where);
            if (Encryptor.keyOf(sealed, where).equals(keys.primary())) {
                return 0;
            }
            String moved = Base64.getEncoder().encodeToString(keys.encrypt(keys.decrypt(sealed, where), where));
            return collection.updateOne(Filters.and(Filters.eq("_id", id), Filters.eq(field, stored)), Updates.set(field, moved))
                .getModifiedCount();
        });
    }

    /**
     * Rewrites the {@code <field>_idx} hashes of a searchable field after {@code index-key}
     * changed. Lookups miss documents until it finishes. Hashes that are already right are left.
     *
     * @param collection the collection
     * @param field      the stored field
     * @return how many hashes were written
     */
    public static long reindex(MongoCollection<Document> collection, String field) {
        String where = collection.getNamespace().getCollectionName() + "." + field;
        Encryptor keys = keys(where);
        return eachDocument(collection, field, (id, stored) -> {
            String hash = Base64.getEncoder().encodeToString(keys.index(keys.decrypt(sealed(stored, where), where), where));
            // Unchanged hashes don't match, so they aren't rewritten or counted.
            return collection.updateOne(Filters.and(Filters.eq("_id", id), Filters.eq(field, stored),
                Filters.ne(field + "_idx", hash)), Updates.set(field + "_idx", hash)).getModifiedCount();
        });
    }

    private interface DocumentWork {
        long apply(Object id, Object stored);
    }

    private static long eachDocument(MongoCollection<Document> collection, String field, DocumentWork work) {
        long count = 0;
        Object after = null;
        while (true) {
            Bson present = Filters.ne(field, null);
            List<Document> batch = collection.find(after == null ? present : Filters.and(present, Filters.gt("_id", after)))
                .projection(new Document("_id", 1).append(field, 1)).sort(Sorts.ascending("_id")).limit(BATCH)
                .into(new ArrayList<>());
            for (Document document : batch) {
                count += work.apply(document.get("_id"), document.get(field));
            }
            if (batch.size() < BATCH) {
                return count;
            }
            after = batch.getLast().get("_id");
        }
    }

    private static byte[] sealed(Object stored, String where) {
        try {
            if (stored instanceof String text) {
                byte[] sealed = Base64.getDecoder().decode(text);
                if (Encryptor.isEncrypted(sealed)) {
                    return sealed;
                }
            }
        } catch (IllegalArgumentException e) {
            // Not base64: reported below.
        }
        throw plain(where, stored);
    }

    private static boolean decrypts(Encryptor keys, String text, String where) {
        try {
            keys.decrypt(text, where);
            return true;
        } catch (EncryptionException e) {
            return false;
        }
    }

    private static Encryptor keys(String where) {
        if (!CURRENT.isBound()) {
            throw new IllegalStateException("The encrypted field " + where + " needs Mongo's keys, but it's being read or"
                + " written outside a generated repository, change listener or migration. Use the repository; a typed driver"
                + " collection (mongo.collection(name, Type.class)) can't encrypt. For a batch job, wrap it in"
                + " mongo.withKeys(...).");
        }
        Encryptor keys = CURRENT.get().keys();
        if (keys == null) {
            throw missing(where);
        }
        return keys;
    }

    /** The message for encrypted fields without keys. */
    static ConfigException missing(String what) {
        return new ConfigException(what + " has @Encrypt fields, but " + Encryptor.SETTINGS + " has no keys. Make one with"
            + " `marlin secrets set " + Encryptor.SETTINGS + ".keys.k1 --generate --profile <profile>`, or set "
            + Encryptor.SETTINGS + ".keys.k1 to 32 random bytes in base64 from your secret store.");
    }
}
