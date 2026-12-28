package dev.blackmarlin.bench.frameworks;

import java.util.List;

/**
 * The queries suite's two queries (ADR 0088), written with one of marlin-data's query builders:
 * {@link TypedQueries} (ADR 0085) or {@link TypeOrmQueries} (ADR 0086). The VARIANT the suite
 * starts the app with picks one.
 */
public interface OrderQueries {

    /** The 50 newest paid orders of customers in {@code country}, with the customer's name. */
    List<PurchaseOrders.PaidOrder> paidOrders(String country);

    /** The 20 customers in {@code country} who paid the most, with their order count and sum. */
    List<PurchaseOrders.CustomerSpend> report(String country);
}
