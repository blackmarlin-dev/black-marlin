package dev.blackmarlin.core.json;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.code_intelligence.jazzer.junit.FuzzTest;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Fuzzes reading request bodies as JSON (ADR 0044): any input either becomes the record or fails
 * with a {@link JsonException} whose message names what's wrong. Anything else is a finding.
 */
class JsonFuzzTest {

    enum Status { OPEN, CLOSED }

    record Line(String sku, int quantity, double price) {
    }

    record Order(UUID id, String customer, Status status, List<Line> lines, Map<String, String> tags, Instant placed,
                 Long version, boolean paid) {
    }

    @FuzzTest(maxDuration = "30s")
    void requestBodies(byte[] body) {
        try {
            Json.read(body, Order.class);
        } catch (JsonException refused) {
            assertNotNull(refused.getMessage());
            assertFalse(refused.getMessage().isBlank(), "an empty error message");
        }
    }
}
