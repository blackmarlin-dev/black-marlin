package dev.blackmarlin.core.json;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class JsonTest {

    record Item(UUID id, String name, int quantity, List<String> tags) {
    }

    record Times(Instant at, LocalDate day, LocalDateTime local, LocalTime time,
                 OffsetDateTime offset, ZonedDateTime zoned, Duration ttl) {
    }

    record Stamped(Instant createdAt) {
    }

    @Test
    void roundTripsRecords() {
        Item item = new Item(UUID.randomUUID(), "Rod \"Pro\"", 3, List.of("a", "b"));
        assertEquals(item, Json.read(Json.write(item), Item.class));
    }

    @Test
    void roundTripsJavaTimeValues() {
        Times times = new Times(
            Instant.parse("2026-01-31T09:30:00.123456Z"),
            LocalDate.of(2026, 1, 31),
            LocalDateTime.of(2026, 1, 31, 9, 30),
            LocalTime.of(9, 30, 15),
            OffsetDateTime.parse("2026-01-31T09:30:00+01:00"),
            ZonedDateTime.of(2026, 1, 31, 9, 30, 0, 0, ZoneId.of("Europe/Paris")),
            Duration.ofMinutes(15));
        assertEquals(times, Json.read(Json.write(times), Times.class));
    }

    @Test
    void rejectsMalformedTimeWithAnExample() {
        JsonException error = assertThrows(JsonException.class,
            () -> Json.read("{\"createdAt\":\"yesterday\"}", Stamped.class));
        assertTrue(error.getMessage().contains("createdAt must be an ISO-8601 Instant"), error.getMessage());
        assertTrue(error.getMessage().contains("2026-01-31T09:30:00Z"), error.getMessage());
    }
}
