package dev.blackmarlin.data;

import java.util.List;
import java.util.function.Function;

/** A text column: {@link Property} plus pattern matching and case-insensitive equality. */
public class TextProperty<E> extends Property<E, String> {

    public TextProperty(String name, String column, String sqlType, Function<E, String> getter) {
        super(name, column, sqlType, getter, Function.identity(), Function.identity(), (row, c) -> row.getString(c));
    }

    /** A joined table's text column. */
    TextProperty(Relation<E, ?> via, String name, String column, String sqlType) {
        super(via, name, column, sqlType, Function.identity(), Function.identity(), (row, c) -> row.getString(c));
    }

    /** A LIKE pattern as written: {@code %} and {@code _} are wildcards. */
    public Condition<E> like(String pattern) {
        return compare("like", pattern);
    }

    /** Starts with {@code prefix}, taken literally. */
    public Condition<E> startsWith(String prefix) {
        return compare("like", Repositories.like(prefix, false, true));
    }

    /** Ends with {@code suffix}, taken literally. */
    public Condition<E> endsWith(String suffix) {
        return compare("like", Repositories.like(suffix, true, false));
    }

    /** Contains {@code part}, taken literally. */
    public Condition<E> contains(String part) {
        return compare("like", Repositories.like(part, true, true));
    }

    /** Contains {@code part}, taken literally and ignoring case, such as for a search box. */
    public Condition<E> containsIgnoreCase(String part) {
        return Condition.of(List.of("lower(", col(), ") like lower(?)"), List.of(Repositories.like(part, true, true)));
    }

    /** Equal, ignoring case. */
    public Condition<E> eqIgnoreCase(String value) {
        if (value == null) {
            throw new NullPointerException("Can't compare " + name() + " with null: use " + name() + ".isNull().");
        }
        return Condition.of(List.of("lower(", col(), ") = lower(?)"), List.of(value));
    }
}
