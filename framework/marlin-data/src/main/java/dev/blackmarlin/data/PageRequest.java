package dev.blackmarlin.data;

/**
 * Which page to load: {@code PageRequest.of(0, 25)}, optionally sorted. Pages count from 0.
 *
 * @param page the page number, from 0
 * @param size rows per page, 1 to 1000
 * @param sort the order; the id breaks ties so pages don't overlap
 */
public record PageRequest(int page, int size, Sort sort) {

    public static final int MAX_SIZE = 1000;

    public PageRequest {
        if (page < 0) {
            throw new IllegalArgumentException("Pages count from 0, so page can't be " + page + ".");
        }
        if (size < 1 || size > MAX_SIZE) {
            throw new IllegalArgumentException("A page holds 1 to " + MAX_SIZE + " rows, not " + size + ".");
        }
        sort = sort == null ? Sort.unsorted() : sort;
    }

    public static PageRequest of(int page, int size) {
        return new PageRequest(page, size, Sort.unsorted());
    }

    public static PageRequest of(int page, int size, Sort sort) {
        return new PageRequest(page, size, sort);
    }

    /** The rows to skip. */
    public long offset() {
        return (long) page * size;
    }
}
