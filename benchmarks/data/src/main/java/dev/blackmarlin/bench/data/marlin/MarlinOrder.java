package dev.blackmarlin.bench.data.marlin;

import dev.blackmarlin.bench.data.Status;
import dev.blackmarlin.data.CreatedAt;
import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.Table;
import dev.blackmarlin.data.UpdatedAt;
import dev.blackmarlin.data.Version;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

@Table("bench_orders")
public record MarlinOrder(
    @Id UUID id,
    String customerEmail,
    Status status,
    BigDecimal total,
    @Version long version,
    @CreatedAt Instant createdAt,
    @UpdatedAt Instant updatedAt) {

    public MarlinOrder withTotal(BigDecimal total) {
        return new MarlinOrder(id, customerEmail, status, total, version, createdAt, updatedAt);
    }
}
