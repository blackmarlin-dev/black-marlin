package dev.blackmarlin.core.json;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.temporal.Temporal;
import java.time.temporal.TemporalAmount;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.TokenStreamLocation;
import tools.jackson.core.exc.StreamReadException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectWriter;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.exc.InvalidFormatException;
import tools.jackson.databind.exc.MismatchedInputException;
import tools.jackson.databind.exc.ValueInstantiationException;
import tools.jackson.databind.json.JsonMapper;

/**
 * JSON for Black Marlin, backed by Jackson 3 (ADR 0007).
 *
 * <p>Records, maps, lists, enums, UUIDs, {@code Optional} and java.time values work out of the
 * box; java.time values are ISO-8601 strings. DTOs can use Jackson annotations such as
 * {@code @JsonProperty}. Unknown properties are ignored, enums match case-insensitively, and
 * errors name the field that's wrong, for example {@code items[2].quantity must be a whole number}.
 */
public final class Json {

    private static final JsonMapper MAPPER = JsonMapper.builder()
        // Keep the order components are declared in, as the docs and tests show them.
        .disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
        .enable(MapperFeature.ACCEPT_CASE_INSENSITIVE_ENUMS)
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        // parse() promises Long and BigDecimal, so numbers never lose precision.
        .enable(DeserializationFeature.USE_LONG_FOR_INTS)
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        // Two values for one key is how JWT and other signed-payload attacks hide data.
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS)
        .disable(DateTimeFeature.WRITE_DURATIONS_AS_TIMESTAMPS)
        .disable(DateTimeFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE)
        .enable(DateTimeFeature.WRITE_DATES_WITH_ZONE_ID)
        .addModule(new tools.jackson.databind.module.SimpleModule("marlin-decimals")
            .addSerializer(BigDecimal.class, new DecimalSerializer()))
        .build();

    /** {@code marlin.json.big-decimal-as-string}; read once as an app starts. */
    private static volatile boolean decimalStrings;

    /**
     * Writes every {@code BigDecimal} as a string ({@code "1250.50"}) rather than a number, for
     * clients whose JSON numbers are doubles. Set from {@code marlin.json.big-decimal-as-string}
     * as the app starts; in one JVM, the app started last decides. Reading accepts both.
     *
     * @param strings true for strings, false (the default) for numbers
     */
    public static void bigDecimalsAsStrings(boolean strings) {
        decimalStrings = strings;
    }

    /** A BigDecimal as Jackson writes a number, or as a plain string with {@link #bigDecimalsAsStrings}. */
    private static final class DecimalSerializer extends tools.jackson.databind.ValueSerializer<BigDecimal> {
        @Override
        public void serialize(BigDecimal value, tools.jackson.core.JsonGenerator out, SerializationContext context) {
            if (decimalStrings) {
                out.writeString(value.toPlainString());
            } else {
                out.writeNumber(value);
            }
        }
    }

    private Json() {
    }

    // Set on the writer for what leaves the app, so @Mask applies there and nowhere else. An
    // attribute of one immutable writer costs nothing per call, unlike binding a scoped value.
    private static final String OUTGOING = "dev.blackmarlin.json.outgoing";
    private static final ObjectWriter OUTGOING_WRITER = MAPPER.writer().withAttribute(OUTGOING, Boolean.TRUE);

    /**
     * Writes a value the app sends out, such as a response body: like {@link #write}, with
     * {@link Mask @Mask} values masked.
     *
     * @param value the value
     * @return compact JSON
     */
    public static String writeOutgoing(Object value) {
        try {
            return OUTGOING_WRITER.writeValueAsString(value);
        } catch (JacksonException e) {
            throw writeError(value, e);
        }
    }

    /**
     * {@link #writeOutgoing} as UTF-8 bytes, written straight from the value: a response body
     * needs no String in between.
     *
     * @param value the value
     * @return compact JSON, in UTF-8
     */
    public static byte[] writeOutgoingBytes(Object value) {
        try {
            return OUTGOING_WRITER.writeValueAsBytes(value);
        } catch (JacksonException e) {
            throw writeError(value, e);
        }
    }

    /** Whether {@code context} is writing for {@link #writeOutgoing}. */
    static boolean outgoing(SerializationContext context) {
        return context.getAttribute(OUTGOING) == Boolean.TRUE;
    }

    /** Writes a value as compact JSON. */
    public static String write(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JacksonException e) {
            throw writeError(value, e);
        }
    }

    private static JsonException writeError(Object value, JacksonException e) {
        String type = value == null ? "null" : value.getClass().getName();
        return new JsonException("Cannot write " + type + " as JSON: " + e.getOriginalMessage()
            + ". Return a record, map, list or simple value, or add Jackson annotations to the type.", e);
    }

    /**
     * Parses JSON into maps, lists, strings, numbers ({@code Long}, {@code BigInteger} or
     * {@code BigDecimal}), booleans and {@code null}.
     */
    public static Object parse(String json) {
        try {
            return MAPPER.readValue(json, Object.class);
        } catch (JacksonException e) {
            throw readError(e);
        }
    }

    /** Parses JSON and converts it to the given type. Errors name the field that's wrong. */
    public static <T> T read(String json, Class<T> type) {
        try {
            return MAPPER.readValue(json, type);
        } catch (JacksonException e) {
            throw readError(e);
        }
    }

    /**
     * Parses JSON into a generic type, such as {@code Json.read(text, new TypeReference<List<Order>>() {})}.
     * Errors name the field that's wrong.
     */
    public static <T> T read(String json, TypeReference<T> type) {
        try {
            return MAPPER.readValue(json, type);
        } catch (JacksonException e) {
            throw readError(e);
        }
    }

    /** Parses UTF-8 JSON bytes and converts them to the given type. */
    public static <T> T read(byte[] json, Class<T> type) {
        try {
            return MAPPER.readValue(json, type);
        } catch (JacksonException e) {
            throw readError(e);
        }
    }

    /** Parses UTF-8 JSON bytes into a generic type. */
    public static <T> T read(byte[] json, TypeReference<T> type) {
        try {
            return MAPPER.readValue(json, type);
        } catch (JacksonException e) {
            throw readError(e);
        }
    }

    /** Writes a value as compact UTF-8 JSON. */
    public static byte[] writeBytes(Object value) {
        try {
            return MAPPER.writeValueAsBytes(value);
        } catch (JacksonException e) {
            String type = value == null ? "null" : value.getClass().getName();
            throw new JsonException("Cannot write " + type + " as JSON: " + e.getOriginalMessage()
                + ". Pass a record, map, list or simple value, or add Jackson annotations to the type.", e);
        }
    }

    // ---------------------------------------------------------------- error messages

    private static JsonException readError(JacksonException e) {
        String where = path(e);
        String message = switch (e) {
            case InvalidFormatException f -> where + " must be " + describe(f.getTargetType()) + "; got " + shown(f.getValue());
            case ValueInstantiationException v -> where + " is invalid: " + rootMessage(v);
            case MismatchedInputException m when isNullForPrimitive(m) -> where + " is required";
            case MismatchedInputException m when m.getTargetType() != null -> where + " must be " + describe(m.getTargetType());
            case StreamReadException s -> "Malformed JSON" + location(s.getLocation()) + ": " + firstLine(s.getOriginalMessage())
                + ". Check for a missing quote, comma or bracket.";
            default -> where + ": " + firstLine(e.getOriginalMessage());
        };
        return new JsonException(message, e);
    }

    private static String path(JacksonException e) {
        StringBuilder out = new StringBuilder();
        for (JacksonException.Reference ref : e.getPath()) {
            if (ref.getPropertyName() != null) {
                if (!out.isEmpty()) {
                    out.append('.');
                }
                out.append(ref.getPropertyName());
            } else if (ref.getIndex() >= 0) {
                out.append('[').append(ref.getIndex()).append(']');
            }
        }
        return out.isEmpty() ? "body" : out.toString();
    }

    private static boolean isNullForPrimitive(MismatchedInputException e) {
        Class<?> target = e.getTargetType();
        return target != null && target.isPrimitive() && String.valueOf(e.getOriginalMessage()).contains("null");
    }

    /** What a value of {@code type} looks like in JSON, for "x must be ..." messages. */
    static String describe(Class<?> type) {
        if (type == String.class || type == char.class || type == Character.class) {
            return "a string";
        }
        if (type == int.class || type == Integer.class || type == long.class || type == Long.class
            || type == short.class || type == Short.class || type == byte.class || type == Byte.class
            || type == BigInteger.class) {
            return "a whole number";
        }
        if (type == double.class || type == Double.class || type == float.class || type == Float.class
            || type == BigDecimal.class || Number.class.isAssignableFrom(type)) {
            return "a number";
        }
        if (type == boolean.class || type == Boolean.class) {
            return "true or false";
        }
        if (type == UUID.class) {
            return "a UUID, for example 3f2b8c1e-5d4a-4b7e-9c2f-1a2b3c4d5e6f";
        }
        if (type.isEnum()) {
            return "one of " + Arrays.toString(type.getEnumConstants());
        }
        if (Temporal.class.isAssignableFrom(type) || TemporalAmount.class.isAssignableFrom(type)) {
            return "an ISO-8601 " + type.getSimpleName() + ", for example " + isoExample(type);
        }
        if (type.isArray() || Collection.class.isAssignableFrom(type)) {
            return "an array";
        }
        if (Map.class.isAssignableFrom(type) || type.isRecord() || !type.getName().startsWith("java.")) {
            return "an object";
        }
        return "a " + type.getSimpleName();
    }

    private static String isoExample(Class<?> type) {
        return switch (type.getSimpleName()) {
            case "Instant" -> "2026-01-31T09:30:00Z";
            case "LocalDate" -> "2026-01-31";
            case "LocalDateTime" -> "2026-01-31T09:30:00";
            case "LocalTime" -> "09:30:00";
            case "OffsetDateTime" -> "2026-01-31T09:30:00+01:00";
            case "ZonedDateTime" -> "2026-01-31T09:30:00+01:00[Europe/Paris]";
            case "Duration" -> "PT15M";
            case "Period" -> "P1M";
            case "YearMonth" -> "2026-01";
            case "Year" -> "2026";
            default -> "an ISO-8601 value";
        };
    }

    private static String shown(Object value) {
        return value instanceof String s ? "\"" + s + "\"" : String.valueOf(value);
    }

    private static String rootMessage(Throwable e) {
        Throwable cause = e;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        return cause == e && e instanceof JacksonException j ? firstLine(j.getOriginalMessage()) : String.valueOf(cause.getMessage());
    }

    private static String location(TokenStreamLocation at) {
        return at == null || at.getLineNr() < 0 ? "" : " at line " + at.getLineNr() + ", column " + at.getColumnNr();
    }

    private static String firstLine(String message) {
        if (message == null) {
            return "unknown error";
        }
        List<String> lines = message.lines().toList();
        return lines.isEmpty() ? message : lines.getFirst();
    }
}
