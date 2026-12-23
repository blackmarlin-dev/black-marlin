package dev.blackmarlin.tests.mongo.app;

import dev.blackmarlin.mongo.Document;
import dev.blackmarlin.mongo.Encrypt;
import dev.blackmarlin.mongo.Id;
import dev.blackmarlin.mongo.Unique;
import org.bson.types.ObjectId;

@Document("patients")
public record Patient(@Id ObjectId id, String name, @Unique @Encrypt(searchable = true) String nationalId,
                      @Encrypt byte[] scan) {
}
