package dev.blackmarlin.mongo;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import org.bson.types.Binary;
import org.bson.types.Decimal128;

/** Scalar conversions used by generated codecs. No record inspection is needed at runtime. */
public final class Values {
    private Values() {
    }

    public static Object write(Object value) {
        return switch (value) {
            case null -> null;
            case UUID uuid -> uuid.toString();
            case Instant instant -> Date.from(instant);
            case LocalDate date -> date.toString();
            case BigDecimal decimal -> new Decimal128(decimal);
            case Enum<?> name -> name.name();
            case Float number -> number.doubleValue();
            case Short number -> number.intValue();
            case Byte number -> number.intValue();
            case byte[] bytes -> new Binary(bytes);
            default -> value;
        };
    }

    public static Object tenant(String value, Class<?> type) {
        if (type == UUID.class) return UUID.fromString(value);
        if (type == Long.class || type == long.class) return Long.valueOf(value);
        return value;
    }

    public static Object subject(String value, Class<?> type) {
        return tenant(value, type);
    }

    /** Maps a nullable list, retaining null elements. */
    public static <T, R> List<R> map(List<T> values, Function<T, R> mapper) {
        return values == null ? null : values.stream().map(v -> v == null ? null : mapper.apply(v)).toList();
    }

    public static <R> List<R> mapValue(Object value, Function<Object, R> mapper) {
        if (value == null) return null;
        if (!(value instanceof List<?> items)) {
            throw new IllegalArgumentException("A MongoDB array field must contain a list.");
        }
        return items.stream().map(item -> item == null ? null : mapper.apply(item)).toList();
    }

    public static int intValue(Object value) { return value == null ? 0 : ((Number) value).intValue(); }
    public static Integer integer(Object value) { return value == null ? null : ((Number) value).intValue(); }
    public static Long longValue(Object value) { return value == null ? null : ((Number) value).longValue(); }
    public static Double doubleValue(Object value) { return value == null ? null : ((Number) value).doubleValue(); }
    public static Float floatValue(Object value) { return value == null ? null : ((Number) value).floatValue(); }
    public static Short shortValue(Object value) { return value == null ? null : ((Number) value).shortValue(); }
    public static Byte byteValue(Object value) { return value == null ? null : ((Number) value).byteValue(); }
    public static UUID uuid(Object value) { return value == null ? null : UUID.fromString((String) value); }
    public static Instant instant(Object value) { return value == null ? null : ((Date) value).toInstant(); }
    public static LocalDate date(Object value) { return value == null ? null : LocalDate.parse((String) value); }
    public static BigDecimal decimal(Object value) { return value == null ? null : ((Decimal128) value).bigDecimalValue(); }
    public static byte[] bytes(Object value) { return value == null ? null : ((Binary) value).getData(); }
    public static <E extends Enum<E>> E enumValue(Object value, Function<String, E> parse) {
        return value == null ? null : parse.apply((String) value);
    }
}
