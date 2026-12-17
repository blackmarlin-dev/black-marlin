package {{pkg}};

import java.time.Instant;
import java.util.UUID;

public record {{Singular}}(UUID id, String name, Instant createdAt) {
}
