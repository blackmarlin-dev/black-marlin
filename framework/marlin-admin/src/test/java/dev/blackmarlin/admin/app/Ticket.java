package dev.blackmarlin.admin.app;

import dev.blackmarlin.core.json.Mask;
import dev.blackmarlin.data.CreatedAt;
import dev.blackmarlin.data.Encrypt;
import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.Table;
import dev.blackmarlin.data.TenantId;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** A support ticket, kept apart by tenant. */
@Table("tickets")
public record Ticket(
    @Id UUID id,
    String number,
    @Mask(style = Mask.Style.EMAIL, unless = "customers.read-pii") String email,
    Status status,
    boolean urgent,
    BigDecimal total,
    @Encrypt String note,
    @TenantId String tenantId,
    @CreatedAt Instant createdAt) {

    public enum Status { OPEN, WAITING, CLOSED }
}
