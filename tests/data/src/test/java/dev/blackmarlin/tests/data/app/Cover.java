package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.Table;
import java.util.UUID;

/** At most one per book, though the table doesn't enforce it. */
@Table("covers")
public record Cover(@Id UUID id, UUID bookId, String url) {
}
