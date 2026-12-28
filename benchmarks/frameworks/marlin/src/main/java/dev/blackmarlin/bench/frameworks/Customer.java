package dev.blackmarlin.bench.frameworks;

import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.Table;

/** A customer of the queries suite (ADR 0088); PurchaseOrder.customerId refers to it. */
@Table("customers")
public record Customer(@Id Integer id, String name, String country) {
}
