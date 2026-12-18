package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.Table;
import dev.blackmarlin.data.TenantId;
import java.util.UUID;

/** A tenant-scoped entity: every query filters by tenant_id. */
@Table("notes")
public record Note(@Id UUID id, @TenantId String tenantId, String title) {

    public static Note titled(String title) {
        return new Note(null, null, title);
    }
}
