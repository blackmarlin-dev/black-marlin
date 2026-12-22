package dev.blackmarlin.mongo;

/** Compile-time description of a document component used for system fields and query scoping. */
public record DocumentField(String component, String stored, Kind kind, Class<?> type) {
    public enum Kind { VALUE, ID, CREATED_AT, UPDATED_AT, CREATED_BY, UPDATED_BY, DELETED_AT, TENANT_ID, VERSION }
}
