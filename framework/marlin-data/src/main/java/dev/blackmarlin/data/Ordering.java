package dev.blackmarlin.data;

/**
 * One column of an ORDER BY: {@code Order_.createdAt.desc()}.
 *
 * @param property   the property
 * @param descending whether larger values come first
 */
public record Ordering<E>(Property<E, ?> property, boolean descending) {

    /** {@code column} or {@code column desc}. */
    public String sql() {
        return property.column() + (descending ? " desc" : "");
    }
}
