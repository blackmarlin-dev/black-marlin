package dev.blackmarlin.bench.frameworks;

import dev.blackmarlin.data.CreatedAt;
import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.Table;
import dev.blackmarlin.data.Version;
import java.math.BigDecimal;
import java.time.Instant;

/** An order of the data and queries suites (ADR 0088). The database gives new rows their id. */
@Table("orders")
public record PurchaseOrder(@Id Long id, int customerId, String status, BigDecimal total, @Version long version,
                            @CreatedAt Instant createdAt) {

    public PurchaseOrder withTotal(BigDecimal total) {
        return new PurchaseOrder(id, customerId, status, total, version, createdAt);
    }
}
