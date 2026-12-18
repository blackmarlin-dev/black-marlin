package dev.blackmarlin.data;

import java.util.List;
import java.util.function.Function;

/**
 * One page of a keyset query: the rows, and the cursor for the next page, or {@code null} on the
 * last one. Send {@code next} to clients as is; it's opaque to them.
 *
 * @param items the rows
 * @param next  the cursor for {@code select().slice(size, next)}, or {@code null}
 */
public record Slice<T>(List<T> items, String next) {

    public Slice {
        items = List.copyOf(items);
    }

    public boolean hasNext() {
        return next != null;
    }

    /** The same slice with each row converted, such as to a response record. */
    public <R> Slice<R> map(Function<? super T, ? extends R> mapper) {
        return new Slice<>(items.stream().<R>map(mapper).toList(), next);
    }
}
