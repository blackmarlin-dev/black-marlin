package dev.blackmarlin.mongo;

import java.util.List;
import java.util.function.Function;

/** A page of documents and the total number matching the query. */
public record Page<T>(List<T> items, int page, int size, long total) {
    public Page {
        items = List.copyOf(items);
    }

    public boolean hasNext() {
        return ((long) page + 1) * size < total;
    }

    public <R> Page<R> map(Function<? super T, ? extends R> mapper) {
        return new Page<>(items.stream().<R>map(mapper).toList(), page, size, total);
    }
}
