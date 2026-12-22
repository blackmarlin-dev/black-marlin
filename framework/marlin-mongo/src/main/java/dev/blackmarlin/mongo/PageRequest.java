package dev.blackmarlin.mongo;

/** A page numbered from zero. The id breaks ties in the requested sort. */
public record PageRequest(int page, int size, Sort sort) {
    public PageRequest {
        if (page < 0 || size < 1 || size > 1000) {
            throw new IllegalArgumentException("Use a page from 0 and a size from 1 to 1000.");
        }
        sort = sort == null ? Sort.by() : sort;
    }

    public static PageRequest of(int page, int size) {
        return new PageRequest(page, size, null);
    }

    public static PageRequest of(int page, int size, Sort sort) {
        return new PageRequest(page, size, sort);
    }
}
