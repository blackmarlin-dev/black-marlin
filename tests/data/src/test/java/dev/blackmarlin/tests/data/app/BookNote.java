package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.Table;
import dev.blackmarlin.data.TenantId;
import java.util.UUID;

/** A tenant's note on a book; the books themselves are shared. */
@Table("book_notes")
public record BookNote(@Id UUID id, @TenantId String tenantId, UUID bookId, String text) {
}
