package dev.blackmarlin.bench.frameworks;

import dev.blackmarlin.data.CrudRepository;
import dev.blackmarlin.data.Repository;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

@Repository
public interface PurchaseOrders extends CrudRepository<PurchaseOrder, Long> {

    List<PurchaseOrder> findTop50ByStatusOrderByCreatedAtDesc(String status);

    /** A paid order with its customer's name: the queries suite's join. */
    record PaidOrder(Long id, BigDecimal total, String customer, Instant createdAt) {
    }

    /** A customer's paid orders, counted and summed: the queries suite's report. */
    record CustomerSpend(int customerId, String customer, long orders, BigDecimal total) {
    }
}
