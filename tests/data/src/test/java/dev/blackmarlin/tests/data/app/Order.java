package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.CreatedAt;
import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.Json;
import dev.blackmarlin.data.Table;
import dev.blackmarlin.data.Unique;
import dev.blackmarlin.data.UpdatedAt;
import dev.blackmarlin.data.Version;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Table("orders")
public record Order(
    @Id UUID id,
    @Unique String reference,
    String customerEmail,
    Status status,
    BigDecimal total,
    List<String> tags,
    @Json Address shipTo,
    @Version long version,
    @CreatedAt Instant createdAt,
    @UpdatedAt Instant updatedAt) {

    public enum Status { NEW, PAID, SHIPPED }

    public record Address(String street, String city) {
    }

    public static Order of(String reference, String email, Status status, String total) {
        return new Order(null, reference, email, status, new BigDecimal(total), List.of(), null, 0, null, null);
    }

    public Order withStatus(Status status) {
        return new Order(id, reference, customerEmail, status, total, tags, shipTo, version, createdAt, updatedAt);
    }

    public Order withTotal(String total) {
        return new Order(id, reference, customerEmail, status, new BigDecimal(total), tags, shipTo, version, createdAt, updatedAt);
    }
}
