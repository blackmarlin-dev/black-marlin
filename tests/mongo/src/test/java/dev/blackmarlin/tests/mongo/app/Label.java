package dev.blackmarlin.tests.mongo.app;

import dev.blackmarlin.mongo.Document;
import dev.blackmarlin.mongo.Id;
import java.util.UUID;

/** A UUID id, stored as its string: a change listener gets it back as a UUID. */
@Document("labels")
public record Label(@Id UUID id, String name) {
}
