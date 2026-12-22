package dev.blackmarlin.tests.mongo.app;

import dev.blackmarlin.mongo.Document;
import dev.blackmarlin.mongo.Field;
import dev.blackmarlin.mongo.Id;
import dev.blackmarlin.mongo.Index;
import dev.blackmarlin.mongo.Unique;
import dev.blackmarlin.validation.NotBlank;
import java.time.Instant;
import java.util.List;
import org.bson.types.ObjectId;

@Document("orders")
@Index(value = {"status", "createdAt desc"}, name = "status_created")
public record Order(
    @Id ObjectId id,
    @Unique @NotBlank String email,
    State status,
    Instant createdAt,
    Address shipping,
    List<String> tags) {

    public enum State {
        OPEN,
        CLOSED
    }

    public record Address(String city, @Field("postal_code") int postalCode) {
    }
}
