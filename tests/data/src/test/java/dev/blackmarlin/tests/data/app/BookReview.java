package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.DeletedAt;
import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.Table;
import java.time.Instant;
import java.util.UUID;

/** A review of a book, soft-deleted: joins through Book_.reviews skip deleted ones. */
@Table("book_reviews")
public record BookReview(@Id UUID id, UUID bookId, int stars, @DeletedAt Instant deletedAt) {
}
