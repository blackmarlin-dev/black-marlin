package dev.blackmarlin.core.json;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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

    enum Status { PENDING, PAID }

    record Order(Status status, List<Line> lines, Optional<String> note) {
    }

    record Line(String sku, int quantity) {
    }

    record Email(String value) {
        Email {
            if (!value.contains("@")) {
                throw new IllegalArgumentException("not an email address");
            }
        }
    }

    record Signup(Email email) {
    }

    record Broken(String value) {
        @Override
        public String value() {
            throw new IllegalStateException("boom");
        }
    }

    // ---------------------------------------------------------------- round trips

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
    void writesJavaTimeAsIsoStrings() {
        assertEquals("{\"createdAt\":\"2026-01-31T09:30:00Z\"}", Json.write(new Stamped(Instant.parse("2026-01-31T09:30:00Z"))));
        assertEquals("\"PT15M\"", Json.write(Duration.ofMinutes(15)));
    }

    @Test
    void keepsRecordComponentOrder() {
        assertEquals("{\"sku\":\"rod\",\"quantity\":2}", Json.write(new Line("rod", 2)));
    }

    @Test
    void writesOptionalAsItsValueOrNull() {
        assertEquals("{\"status\":\"PAID\",\"lines\":[],\"note\":\"gift\"}",
            Json.write(new Order(Status.PAID, List.of(), Optional.of("gift"))));
        assertEquals("{\"status\":\"PAID\",\"lines\":[],\"note\":null}",
            Json.write(new Order(Status.PAID, List.of(), Optional.empty())));
    }

    @Test
    void readsEnumsCaseInsensitivelyAndIgnoresUnknownProperties() {
        Order order = Json.read("{\"status\":\"paid\",\"lines\":[],\"extra\":true}", Order.class);
        assertEquals(Status.PAID, order.status());
        assertEquals(Optional.empty(), order.note());
    }

    @Test
    void parsesToMapsListsLongsAndBigDecimals() {
        Map<?, ?> value = assertInstanceOf(Map.class, Json.parse("{\"n\":1,\"x\":1.10,\"list\":[true,null]}"));
        assertEquals(1L, value.get("n"));
        assertEquals(new BigDecimal("1.10"), value.get("x"));
        assertEquals(java.util.Arrays.asList(true, null), value.get("list"));
        assertNull(Json.parse("null"));
    }

    // ---------------------------------------------------------------- errors name the field

    private static String readError(String json, Class<?> type) {
        return assertThrows(JsonException.class, () -> Json.read(json, type)).getMessage();
    }

    @Test
    void wrongTypeNamesTheNestedField() {
        String message = readError("{\"status\":\"PAID\",\"lines\":[{\"sku\":\"a\",\"quantity\":1},{\"sku\":\"b\",\"quantity\":\"lots\"}]}", Order.class);
        assertEquals("lines[1].quantity must be a whole number; got \"lots\"", message);
    }

    @Test
    void unknownEnumValueListsTheChoices() {
        assertTrue(readError("{\"status\":\"shipped\"}", Order.class).startsWith("status must be one of [PENDING, PAID]"));
    }

    @Test
    void malformedTimeShowsAnExample() {
        String message = readError("{\"createdAt\":\"yesterday\"}", Stamped.class);
        assertTrue(message.contains("createdAt must be an ISO-8601 Instant, for example 2026-01-31T09:30:00Z"), message);
    }

    @Test
    void nullForAPrimitiveIsRequired() {
        assertEquals("quantity is required", readError("{\"sku\":\"a\",\"quantity\":null}", Line.class));
    }

    @Test
    void constructorValidationBecomesAFieldError() {
        assertEquals("email is invalid: not an email address", readError("{\"email\":{\"value\":\"nope\"}}", Signup.class));
    }

    @Test
    void wrongShapeAtTheTop() {
        assertTrue(readError("[1,2]", Line.class).startsWith("body must be an object"));
    }

    @Test
    void malformedJsonShowsWhere() {
        String message = readError("{\"sku\": \"a\",}", Line.class);
        assertTrue(message.startsWith("Malformed JSON at line 1, column"), message);
        assertTrue(message.endsWith("Check for a missing quote, comma or bracket."), message);
    }

    @Test
    void rejectsDuplicateKeys() {
        assertThrows(JsonException.class, () -> Json.parse("{\"alg\":\"none\",\"alg\":\"HS256\"}"));
    }

    @Test
    void rejectsTrailingContent() {
        assertThrows(JsonException.class, () -> Json.parse("{} {}"));
    }

    @Test
    void writeErrorsSayWhatToReturn() {
        String message = assertThrows(JsonException.class, () -> Json.write(new Broken("x"))).getMessage();
        assertTrue(message.startsWith("Cannot write dev.blackmarlin.core.json.JsonTest$Broken as JSON"), message);
        assertTrue(message.contains("Return a record, map, list or simple value"), message);
    }

    record Price(java.math.BigDecimal amount) {
    }

    @Test
    void bigDecimalsAreNumbersUnlessTheAppAsksForStrings() {
        Price price = new Price(new java.math.BigDecimal("1250.50"));
        assertEquals("{\"amount\":1250.50}", Json.write(price));
        try {
            Json.bigDecimalsAsStrings(true);
            assertEquals("{\"amount\":\"1250.50\"}", Json.write(price));
            assertEquals("{\"amount\":\"1250.50\"}", Json.writeOutgoing(price));
            assertEquals(price, Json.read("{\"amount\":\"1250.50\"}", Price.class));
            assertEquals(price, Json.read("{\"amount\":1250.50}", Price.class));
        } finally {
            Json.bigDecimalsAsStrings(false);
        }
    }
}
