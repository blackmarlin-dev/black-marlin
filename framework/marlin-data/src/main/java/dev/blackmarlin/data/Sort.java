package dev.blackmarlin.data;

import java.util.ArrayList;
import java.util.List;

/**
 * An order for results, by entity property names: {@code Sort.by("createdAt").descending()}.
 * Names are checked against the entity when the query runs, so a client can't sort by SQL.
 *
 * @param orders the properties in priority order
 */
public record Sort(List<Order> orders) {

    /** One property and its direction. */
    public record Order(String property, boolean ascending) {
    }

    public Sort {
        orders = List.copyOf(orders);
    }

    /** Ascending by these properties. */
    public static Sort by(String... properties) {
        List<Order> out = new ArrayList<>();
        for (String p : properties) {
            out.add(new Order(p, true));
        }
        return new Sort(out);
    }

    /** No particular order beyond the id. */
    public static Sort unsorted() {
        return new Sort(List.of());
    }

    /** The same properties, the last one descending. */
    public Sort descending() {
        return last(false);
    }

    public Sort ascending() {
        return last(true);
    }

    /** These orders, then {@code property} ascending. */
    public Sort and(String property) {
        List<Order> out = new ArrayList<>(orders);
        out.add(new Order(property, true));
        return new Sort(out);
    }

    private Sort last(boolean ascending) {
        if (orders.isEmpty()) {
            throw new IllegalStateException("Name a property first: Sort.by(\"createdAt\").descending().");
        }
        List<Order> out = new ArrayList<>(orders);
        out.set(out.size() - 1, new Order(out.getLast().property(), ascending));
        return new Sort(out);
    }
}
