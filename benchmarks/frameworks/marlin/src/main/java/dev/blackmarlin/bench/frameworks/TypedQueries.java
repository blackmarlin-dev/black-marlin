package dev.blackmarlin.bench.frameworks;

import java.util.List;

/** The two queries in marlin-data's typed builder (ADR 0085), as its guide writes them. */
public final class TypedQueries implements OrderQueries {

    private final PurchaseOrders orders;

    public TypedQueries(PurchaseOrders orders) {
        this.orders = orders;
    }

    @Override
    public List<PurchaseOrders.PaidOrder> paidOrders(String country) {
        return orders.select(PurchaseOrders.PaidOrder.class)
            .columns(PurchaseOrder_.id, PurchaseOrder_.total, PurchaseOrder_.customer.name, PurchaseOrder_.createdAt)
            .join(PurchaseOrder_.customer)
            .where(PurchaseOrder_.status.eq("PAID").and(PurchaseOrder_.customer.country.eq(country)))
            .orderBy(PurchaseOrder_.createdAt.desc())
            .limit(50)
            .list();
    }

    @Override
    public List<PurchaseOrders.CustomerSpend> report(String country) {
        return orders.select(PurchaseOrders.CustomerSpend.class)
            .columns(PurchaseOrder_.customerId, PurchaseOrder_.customer.name, PurchaseOrder_.id.count(),
                PurchaseOrder_.total.sum())
            .join(PurchaseOrder_.customer)
            .where(PurchaseOrder_.status.eq("PAID").and(PurchaseOrder_.customer.country.eq(country)))
            .groupBy(PurchaseOrder_.customerId, PurchaseOrder_.customer.name)
            .orderBy(PurchaseOrder_.total.sum().desc())
            .limit(20)
            .list();
    }
}
