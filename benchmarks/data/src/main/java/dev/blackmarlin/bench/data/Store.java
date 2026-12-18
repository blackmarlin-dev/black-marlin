package dev.blackmarlin.bench.data;

import java.util.UUID;

/**
 * The operations every stack runs, each the way that stack's documentation writes it. Results
 * are returned so the benchmark consumes them.
 */
public interface Store extends AutoCloseable {

    /** One row by primary key. */
    Object findById(UUID id);

    /** The 50 newest PAID orders. */
    Object newestPaid();

    /** One new row. */
    Object insertOne();

    /** {@code rows} new rows in one call. */
    Object insertBatch(int rows);

    /** Read a row, change its total, write it back with a version check. */
    Object updateTotal(UUID id);

    /** The first two pages of 50 PAID orders, newest first, by keyset. */
    Object keysetTwoPages();

    @Override
    void close();
}
