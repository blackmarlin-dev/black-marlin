package dev.blackmarlin.tests.mongo.app;

import dev.blackmarlin.mongo.Document;
import dev.blackmarlin.mongo.Id;
import org.bson.types.ObjectId;

/** Nothing here is required, so its validator has no "required" list, which MongoDB refuses when empty. */
@Document("notes")
public record Note(@Id ObjectId id, String text) {
}
