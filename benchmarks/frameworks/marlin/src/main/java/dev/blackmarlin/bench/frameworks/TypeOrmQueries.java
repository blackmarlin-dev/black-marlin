package dev.blackmarlin.bench.frameworks;

import java.util.List;
import java.util.Map;

/** The two queries in marlin-data's builder with TypeORM's syntax (ADR 0086), as its guide writes them. */
public final class TypeOrmQueries implements OrderQueries {

    private final PurchaseOrders orders;

    public TypeOrmQueries(PurchaseOrders orders) {
        this.orders = orders;
    }

    @Override
    public List<PurchaseOrders.PaidOrder> paidOrders(String country) {
        return orders.createQueryBuilder("order")
            .innerJoin("order.customer", "customer")
            .select("order.id", "id")
            .addSelect("order.total", "total")
            .addSelect("customer.name", "customer")
            .addSelect("order.createdAt", "createdAt")
            .where("order.status = :status", Map.of("status", "PAID"))
            .andWhere("customer.country = :country", Map.of("country", country))
            .orderBy("order.createdAt", "DESC")
            .limit(50)
            .getMany(PurchaseOrders.PaidOrder.class);
    }

    @Override
    public List<PurchaseOrders.CustomerSpend> report(String country) {
        return orders.createQueryBuilder("order")
            .innerJoin("order.customer", "customer")
            .select("order.customerId", "customerId")
            .addSelect("customer.name", "customer")
            .addSelect("COUNT(order.id)", "orders")
            .addSelect("SUM(order.total)", "total")
            .where("order.status = :status", Map.of("status", "PAID"))
            .andWhere("customer.country = :country", Map.of("country", country))
            .groupBy("order.customerId")
            .addGroupBy("customer.name")
            .orderBy("total", "DESC")
            .limit(20)
            .getMany(PurchaseOrders.CustomerSpend.class);
    }
}
