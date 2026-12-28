package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.Audited;
import dev.blackmarlin.data.DeletedAt;
import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.Table;
import java.time.Instant;
import java.util.UUID;

/** Soft-deleted and audited, with basic entries. */
@Audited
@Table("drafts")
public record Draft(@Id UUID id, String body, @DeletedAt Instant deletedAt) {

    public static Draft of(String body) {
        return new Draft(null, body, null);
    }
}
