package dev.blackmarlin.data;

import java.util.List;

/**
 * Parameter values that need more than {@code setObject}. Pass them to {@link Db} like any other
 * parameter.
 */
public final class Sql {

    private Sql() {
    }

    /** A SQL array of {@code type}, such as {@code uuid}, {@code text} or {@code bigint}, for {@code = any(?)}. */
    public static Value array(String type, List<?> values) {
        return new ArrayValue(type, values == null ? null : List.copyOf(values));
    }

    /** A value written as JSON for a {@code jsonb} column, or SQL null. */
    public static Value json(Object value) {
        return new JsonValue(value == null ? null : dev.blackmarlin.core.json.Json.write(value));
    }

    /** A parameter {@link Db} binds specially. */
    public sealed interface Value permits ArrayValue, JsonValue {
    }

    record ArrayValue(String type, List<?> values) implements Value {
    }

    record JsonValue(String json) implements Value {
    }
}
