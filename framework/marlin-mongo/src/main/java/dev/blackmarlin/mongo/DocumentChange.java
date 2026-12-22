package dev.blackmarlin.mongo;

import java.time.Instant;
import java.util.List;

/**
 * One change to a {@link Document} collection, as an {@link OnChange} method gets it.
 *
 * @param operation     what happened
 * @param id            the document's id, as the record's @Id type (an ObjectId, UUID, String, ...), for
 *                      every operation
 * @param document      the document after the change; null for a delete, or when it was deleted
 *                      before the change was read
 * @param changedFields the fields an update set or removed, as stored; empty for other operations
 * @param at            when the change happened in MongoDB
 * @param <T>           the document record
 */
public record DocumentChange<T>(Operation operation, Object id, T document, List<String> changedFields, Instant at) {

    public DocumentChange {
        changedFields = changedFields == null ? List.of() : List.copyOf(changedFields);
    }

    /** What happened to the document. */
    public enum Operation {
        INSERT, UPDATE, REPLACE, DELETE
    }
}
