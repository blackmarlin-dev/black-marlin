package dev.blackmarlin.core.json;

import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.time.temporal.Temporal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Minimal JSON reader and writer for the 0.x skeleton.
 *
 * <p>It handles maps, lists, arrays, records, enums, strings, numbers, booleans, UUIDs, URIs and
 * java.time values. Records are read and written through their components. This class is a
 * placeholder: the planned JSON engine generates codecs at compile time and drops the reflection
 * used here for records.
 */
public final class Json {

    private Json() {
    }

    // ---------------------------------------------------------------- writing

    /** Writes a value as compact JSON. */
    public static String write(Object value) {
        StringBuilder out = new StringBuilder();
        write(value, out);
        return out.toString();
    }

    private static void write(Object value, StringBuilder out) {
        switch (value) {
            case null -> out.append("null");
            case CharSequence s -> quote(s.toString(), out);
            case Character c -> quote(c.toString(), out);
            case Boolean b -> out.append(b);
            case Double d when d.isNaN() || d.isInfinite() -> out.append("null");
            case Float f when f.isNaN() || f.isInfinite() -> out.append("null");
            case Number n -> out.append(n);
            case Enum<?> e -> quote(e.name(), out);
            case UUID u -> quote(u.toString(), out);
            case URI u -> quote(u.toString(), out);
            case Temporal t -> quote(t.toString(), out);
            case java.time.Duration d -> quote(d.toString(), out);
            case Optional<?> o -> write(o.orElse(null), out);
            case Map<?, ?> m -> writeMap(m, out);
            case Iterable<?> it -> writeIterable(it, out);
            case Record r -> writeRecord(r, out);
            default -> {
                if (value.getClass().isArray()) {
                    writeArray(value, out);
                } else {
                    throw new JsonException("No JSON encoding for " + value.getClass().getName()
                        + ". Use a record, map, list or simple value.");
                }
            }
        }
    }

    private static void writeMap(Map<?, ?> map, StringBuilder out) {
        out.append('{');
        boolean first = true;
        for (Map.Entry<?, ?> e : map.entrySet()) {
            if (!first) {
                out.append(',');
            }
            first = false;
            quote(String.valueOf(e.getKey()), out);
            out.append(':');
            write(e.getValue(), out);
        }
        out.append('}');
    }

    private static void writeIterable(Iterable<?> items, StringBuilder out) {
        out.append('[');
        boolean first = true;
        for (Object item : items) {
            if (!first) {
                out.append(',');
            }
            first = false;
            write(item, out);
        }
        out.append(']');
    }

    private static void writeArray(Object array, StringBuilder out) {
        out.append('[');
        int length = Array.getLength(array);
        for (int i = 0; i < length; i++) {
            if (i > 0) {
                out.append(',');
            }
            write(Array.get(array, i), out);
        }
        out.append(']');
    }

    private static void writeRecord(Record record, StringBuilder out) {
        out.append('{');
        boolean first = true;
        for (RecordComponent component : record.getClass().getRecordComponents()) {
            if (!first) {
                out.append(',');
            }
            first = false;
            quote(component.getName(), out);
            out.append(':');
            try {
                var accessor = component.getAccessor();
                accessor.setAccessible(true);
                write(accessor.invoke(record), out);
            } catch (ReflectiveOperationException e) {
                throw new JsonException("Cannot read " + record.getClass().getSimpleName() + "."
                    + component.getName(), e);
            }
        }
        out.append('}');
    }

    private static void quote(String s, StringBuilder out) {
        out.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }

    // ---------------------------------------------------------------- reading

    /**
     * Parses JSON into maps, lists, strings, numbers ({@code Long} or {@code BigDecimal}),
     * booleans and {@code null}.
     */
    public static Object parse(String json) {
        Parser parser = new Parser(json);
        Object value = parser.value();
        parser.skipWhitespace();
        if (!parser.atEnd()) {
            throw parser.error("Unexpected content after the JSON value");
        }
        return value;
    }

    /** Parses JSON and converts it to the given type. */
    public static <T> T read(String json, Class<T> type) {
        @SuppressWarnings("unchecked")
        T result = (T) convert(parse(json), type, "body");
        return result;
    }

    /** Converts a parsed JSON value (maps, lists, scalars) to the given type. */
    public static Object convert(Object value, Type type, String where) {
        Class<?> raw = rawClass(type);
        if (value == null) {
            if (raw.isPrimitive()) {
                throw new JsonException(where + " is required");
            }
            return raw == Optional.class ? Optional.empty() : null;
        }
        if (raw == Object.class) {
            return value;
        }
        if (raw == String.class) {
            return value.toString();
        }
        if (raw == Optional.class) {
            return Optional.ofNullable(convert(value, typeArgument(type, 0), where));
        }
        if (raw == int.class || raw == Integer.class) {
            return number(value, where).intValueExact();
        }
        if (raw == long.class || raw == Long.class) {
            return number(value, where).longValueExact();
        }
        if (raw == double.class || raw == Double.class) {
            return number(value, where).doubleValue();
        }
        if (raw == float.class || raw == Float.class) {
            return number(value, where).floatValue();
        }
        if (raw == BigDecimal.class) {
            return number(value, where);
        }
        if (raw == BigInteger.class) {
            return number(value, where).toBigIntegerExact();
        }
        if (raw == boolean.class || raw == Boolean.class) {
            if (value instanceof Boolean b) {
                return b;
            }
            throw new JsonException(where + " must be true or false");
        }
        if (raw == UUID.class) {
            try {
                return UUID.fromString(value.toString());
            } catch (IllegalArgumentException e) {
                throw new JsonException(where + " must be a UUID");
            }
        }
        if (raw == URI.class) {
            return URI.create(value.toString());
        }
        if (Temporal.class.isAssignableFrom(raw) || raw == java.time.Duration.class) {
            return readTime(value.toString(), raw, where);
        }
        if (raw.isEnum()) {
            for (Object constant : raw.getEnumConstants()) {
                if (((Enum<?>) constant).name().equalsIgnoreCase(value.toString())) {
                    return constant;
                }
            }
            throw new JsonException(where + " must be one of " + List.of(raw.getEnumConstants()));
        }
        if (List.class.isAssignableFrom(raw) || raw == Iterable.class || Set.class.isAssignableFrom(raw)) {
            if (!(value instanceof List<?> list)) {
                throw new JsonException(where + " must be an array");
            }
            Type itemType = typeArgument(type, 0);
            List<Object> items = new ArrayList<>(list.size());
            for (int i = 0; i < list.size(); i++) {
                items.add(convert(list.get(i), itemType, where + "[" + i + "]"));
            }
            return Set.class.isAssignableFrom(raw) ? Set.copyOf(items) : List.copyOf(items);
        }
        if (Map.class.isAssignableFrom(raw)) {
            if (!(value instanceof Map<?, ?> map)) {
                throw new JsonException(where + " must be an object");
            }
            Type valueType = typeArgument(type, 1);
            Map<String, Object> result = new LinkedHashMap<>();
            map.forEach((k, v) -> result.put(k.toString(), convert(v, valueType, where + "." + k)));
            return result;
        }
        if (raw.isRecord()) {
            if (!(value instanceof Map<?, ?> map)) {
                throw new JsonException(where + " must be an object");
            }
            return readRecord(map, raw, where);
        }
        throw new JsonException("Cannot read JSON into " + raw.getName());
    }

    private static Object readRecord(Map<?, ?> map, Class<?> type, String where) {
        RecordComponent[] components = type.getRecordComponents();
        Class<?>[] types = new Class<?>[components.length];
        Object[] args = new Object[components.length];
        for (int i = 0; i < components.length; i++) {
            RecordComponent c = components[i];
            types[i] = c.getType();
            args[i] = convert(map.get(c.getName()), c.getGenericType(),
                where.equals("body") ? c.getName() : where + "." + c.getName());
        }
        try {
            Constructor<?> constructor = type.getDeclaredConstructor(types);
            constructor.setAccessible(true);
            return constructor.newInstance(args);
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause();
            throw new JsonException(where + " is invalid: " + cause.getMessage(), cause);
        } catch (ReflectiveOperationException e) {
            throw new JsonException("Cannot create " + type.getSimpleName(), e);
        }
    }

    // Reads the ISO-8601 strings that write() produces through toString().
    private static Object readTime(String text, Class<?> type, String where) {
        try {
            if (type == java.time.Instant.class) {
                return java.time.Instant.parse(text);
            }
            if (type == java.time.LocalDate.class) {
                return java.time.LocalDate.parse(text);
            }
            if (type == java.time.LocalDateTime.class) {
                return java.time.LocalDateTime.parse(text);
            }
            if (type == java.time.LocalTime.class) {
                return java.time.LocalTime.parse(text);
            }
            if (type == java.time.OffsetDateTime.class) {
                return java.time.OffsetDateTime.parse(text);
            }
            if (type == java.time.ZonedDateTime.class) {
                return java.time.ZonedDateTime.parse(text);
            }
            if (type == java.time.Duration.class) {
                return java.time.Duration.parse(text);
            }
        } catch (java.time.format.DateTimeParseException e) {
            throw new JsonException(where + " must be an ISO-8601 " + type.getSimpleName() + ", for example "
                + isoExample(type) + "; got \"" + text + "\"");
        }
        throw new JsonException("Cannot read JSON into " + type.getName()
            + ". Use Instant, LocalDate, LocalDateTime, LocalTime, OffsetDateTime, ZonedDateTime or Duration.");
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
            default -> "an ISO-8601 value";
        };
    }

    private static BigDecimal number(Object value, String where) {
        return switch (value) {
            case Long l -> BigDecimal.valueOf(l);
            case BigDecimal d -> d;
            case Number n -> new BigDecimal(n.toString());
            default -> throw new JsonException(where + " must be a number");
        };
    }

    private static Class<?> rawClass(Type type) {
        if (type instanceof Class<?> c) {
            return c;
        }
        if (type instanceof ParameterizedType p) {
            return (Class<?>) p.getRawType();
        }
        return Object.class;
    }

    private static Type typeArgument(Type type, int index) {
        if (type instanceof ParameterizedType p && p.getActualTypeArguments().length > index) {
            return p.getActualTypeArguments()[index];
        }
        return Object.class;
    }

    private static final class Parser {
        private final String s;
        private int pos;

        Parser(String s) {
            this.s = s == null ? "" : s;
        }

        boolean atEnd() {
            return pos >= s.length();
        }

        JsonException error(String message) {
            return new JsonException(message + " at position " + pos);
        }

        void skipWhitespace() {
            while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) {
                pos++;
            }
        }

        Object value() {
            skipWhitespace();
            if (atEnd()) {
                throw error("Unexpected end of JSON");
            }
            char c = s.charAt(pos);
            return switch (c) {
                case '{' -> object();
                case '[' -> array();
                case '"' -> string();
                case 't' -> literal("true", Boolean.TRUE);
                case 'f' -> literal("false", Boolean.FALSE);
                case 'n' -> literal("null", null);
                default -> number();
            };
        }

        private Object literal(String word, Object result) {
            if (!s.startsWith(word, pos)) {
                throw error("Invalid value");
            }
            pos += word.length();
            return result;
        }

        private Map<String, Object> object() {
            Map<String, Object> map = new LinkedHashMap<>();
            pos++;
            skipWhitespace();
            if (peek('}')) {
                pos++;
                return map;
            }
            while (true) {
                skipWhitespace();
                if (!peek('"')) {
                    throw error("Expected a property name");
                }
                String key = string();
                skipWhitespace();
                expect(':');
                map.put(key, value());
                skipWhitespace();
                if (peek(',')) {
                    pos++;
                } else if (peek('}')) {
                    pos++;
                    return map;
                } else {
                    throw error("Expected ',' or '}'");
                }
            }
        }

        private List<Object> array() {
            List<Object> list = new ArrayList<>();
            pos++;
            skipWhitespace();
            if (peek(']')) {
                pos++;
                return list;
            }
            while (true) {
                list.add(value());
                skipWhitespace();
                if (peek(',')) {
                    pos++;
                } else if (peek(']')) {
                    pos++;
                    return list;
                } else {
                    throw error("Expected ',' or ']'");
                }
            }
        }

        private String string() {
            pos++;
            StringBuilder out = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') {
                    return out.toString();
                }
                if (c == '\\') {
                    if (atEnd()) {
                        break;
                    }
                    char e = s.charAt(pos++);
                    switch (e) {
                        case '"', '\\', '/' -> out.append(e);
                        case 'n' -> out.append('\n');
                        case 'r' -> out.append('\r');
                        case 't' -> out.append('\t');
                        case 'b' -> out.append('\b');
                        case 'f' -> out.append('\f');
                        case 'u' -> {
                            if (pos + 4 > s.length()) {
                                throw error("Invalid unicode escape");
                            }
                            out.append((char) Integer.parseInt(s.substring(pos, pos + 4), 16));
                            pos += 4;
                        }
                        default -> throw error("Invalid escape");
                    }
                } else {
                    out.append(c);
                }
            }
            throw error("Unterminated string");
        }

        private Object number() {
            int start = pos;
            while (pos < s.length() && "+-0123456789.eE".indexOf(s.charAt(pos)) >= 0) {
                pos++;
            }
            String text = s.substring(start, pos);
            if (text.isEmpty()) {
                throw error("Invalid value");
            }
            try {
                if (text.contains(".") || text.contains("e") || text.contains("E")) {
                    return new BigDecimal(text);
                }
                return Long.parseLong(text);
            } catch (NumberFormatException e) {
                try {
                    return new BigDecimal(text);
                } catch (NumberFormatException e2) {
                    throw error("Invalid number");
                }
            }
        }

        private boolean peek(char c) {
            return pos < s.length() && s.charAt(pos) == c;
        }

        private void expect(char c) {
            if (!peek(c)) {
                throw error("Expected '" + c + "'");
            }
            pos++;
        }
    }
}
