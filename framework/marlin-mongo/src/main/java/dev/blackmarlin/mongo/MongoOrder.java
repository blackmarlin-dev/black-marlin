package dev.blackmarlin.mongo;

/** A typed ascending or descending sort key. */
public record MongoOrder<T>(String field, boolean ascending) {}
