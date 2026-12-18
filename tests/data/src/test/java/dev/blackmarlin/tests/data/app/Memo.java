package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.CreatedBy;
import dev.blackmarlin.data.DeletedAt;
import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.Table;
import dev.blackmarlin.data.UpdatedBy;
import java.time.Instant;
import java.util.UUID;

/** Soft-deleted, with who created and last changed it. */
@Table("memos")
public record Memo(@Id UUID id, String body, @CreatedBy String createdBy, @UpdatedBy String updatedBy,
                   @DeletedAt Instant deletedAt) {

    public static Memo of(String body) {
        return new Memo(null, body, null, null, null);
    }
}
