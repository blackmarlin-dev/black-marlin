package dev.blackmarlin.data;

import java.util.List;
import java.util.function.Function;

/**
 * One page of results and the total count.
 *
 * @param items the rows on this page
 * @param page  the page number, from 0
 * @param size  the page size asked for
 * @param total rows on every page together
 */
public record Page<T>(List<T> items, int page, int size, long total) {

    public Page {
        items = List.copyOf(items);
    }

    public int totalPages() {
        return (int) ((total + size - 1) / size);
    }

    public boolean hasNext() {
        return (long) (page + 1) * size < total;
    }

    /** The same page with each item turned into something else, such as a response DTO. */
    public <R> Page<R> map(Function<? super T, ? extends R> mapper) {
        return new Page<>(items.stream().<R>map(mapper).toList(), page, size, total);
    }
}
