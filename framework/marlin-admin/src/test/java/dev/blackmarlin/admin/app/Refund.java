package dev.blackmarlin.admin.app;

import dev.blackmarlin.data.CreatedAt;
import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.Table;
import java.time.Instant;

@Table("refunds")
public record Refund(@Id Long id, String reason, @CreatedAt Instant createdAt) {
}
