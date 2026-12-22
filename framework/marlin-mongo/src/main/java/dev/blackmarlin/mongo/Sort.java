package dev.blackmarlin.mongo;

import java.util.ArrayList;
import java.util.List;

/** Sort by document component names. Unknown components are rejected by the repository. */
public record Sort(List<Order> orders) {
    public record Order(String property, boolean ascending) {
    }

    public Sort {
        orders = List.copyOf(orders);
    }

    public static Sort by(String... properties) {
        return new Sort(java.util.Arrays.stream(properties).map(p -> new Order(p, true)).toList());
    }

    public Sort descending() {
        if (orders.isEmpty()) {
            throw new IllegalStateException("Name a component first: Sort.by(\"createdAt\").descending().");
        }
        var copy = new ArrayList<>(orders);
        copy.set(copy.size() - 1, new Order(copy.getLast().property(), false));
        return new Sort(copy);
    }

    public Sort and(String property) {
        var copy = new ArrayList<>(orders);
        copy.add(new Order(property, true));
        return new Sort(copy);
    }
}
