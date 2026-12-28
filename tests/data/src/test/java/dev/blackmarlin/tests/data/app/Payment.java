package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.Audited;
import dev.blackmarlin.data.Encrypt;
import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.NotAudited;
import dev.blackmarlin.data.Table;
import dev.blackmarlin.data.TenantId;
import dev.blackmarlin.data.Version;
import java.math.BigDecimal;
import java.util.UUID;

/** Tenant-scoped, with each change's values before and after in marlin_audit_log. */
@Audited(level = Audited.Level.ADVANCED)
@Table("payments")
public record Payment(@Id UUID id, @TenantId String tenantId, String status, BigDecimal amount, @Encrypt String card,
                      @NotAudited String note, @Version long version) {

    public static Payment of(String status, String amount) {
        return new Payment(null, null, status, new BigDecimal(amount), "4111 1111 1111 1111", "first", 0);
    }

    public Payment withStatus(String status) {
        return new Payment(id, tenantId, status, amount, card, note, version);
    }
}
