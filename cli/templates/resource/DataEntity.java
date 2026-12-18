package {{pkg}};

import dev.blackmarlin.data.CreatedAt;
import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.Table;
import dev.blackmarlin.data.UpdatedAt;
import dev.blackmarlin.data.Version;
import java.time.Instant;
import java.util.UUID;

/**
 * A row of {{table}}. Components map to snake_case columns; the database sets the id (a UUIDv7
 * when null), the timestamps and the version.
 */
@Table("{{table}}")
public record {{Singular}}(
    @Id UUID id,
    String name,
    @Version long version,
    @CreatedAt Instant createdAt,
    @UpdatedAt Instant updatedAt) {

    public static {{Singular}} named(String name) {
        return new {{Singular}}(null, name, 0, null, null);
    }

    public {{Singular}} withName(String name) {
        return new {{Singular}}(id, name, version, createdAt, updatedAt);
    }
}
