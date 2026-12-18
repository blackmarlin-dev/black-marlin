package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.Table;
import java.util.UUID;

/** A book with an author and, sometimes, an editor: two foreign keys to authors. */
@Table("books")
public record Book(@Id UUID id, UUID authorId, UUID editorId, String title) {
}
