package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.Table;
import java.util.UUID;

/** A label on books, linked to them through book_tags. */
@Table("tags")
public record Tag(@Id UUID id, String label) {
}
