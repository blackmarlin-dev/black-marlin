package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.CreatedAt;
import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.Table;
import java.time.Instant;

/** An entity whose id the database generates. */
@Table("events")
public record Event(@Id Long id, String name, int weight, @CreatedAt Instant happenedAt) {

    public static Event named(String name, int weight) {
        return new Event(null, name, weight, null);
    }
}
