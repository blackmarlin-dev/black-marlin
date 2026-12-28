package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.CrudRepository;
import dev.blackmarlin.data.Page;
import dev.blackmarlin.data.PageRequest;
import dev.blackmarlin.data.Query;
import dev.blackmarlin.data.Repository;
import dev.blackmarlin.data.Sort;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface Orders extends CrudRepository<Order, UUID> {

    List<Order> findByStatus(Order.Status status);

    Page<Order> findByStatus(Order.Status status, PageRequest page);

    Optional<Order> findByReference(String reference);

    Optional<Order> findFirstByCustomerEmailIgnoreCaseOrderByCreatedAtDesc(String email);

    List<Order> findTop2ByStatusInOrderByTotalDesc(List<Order.Status> statuses);

    List<Order> findByCustomerEmailContaining(String part, Sort sort);

    List<Order> findByTotalBetween(BigDecimal low, BigDecimal high);

    List<Order> findByStatusOrTotalGreaterThanOrderByReference(Order.Status status, BigDecimal total);

    List<Order> findByShipToIsNull();

    List<Summary> findByCustomerEmail(String email);

    long countByStatus(Order.Status status);

    boolean existsByReference(String reference);

    long deleteByStatusAndCreatedAtBefore(Order.Status status, Instant before);

    @Query("status = :status and total >= :min order by total desc")
    List<Order> atLeast(Order.Status status, BigDecimal min);

    @Query("customer_email = :email")
    Page<Order> ofCustomer(String email, PageRequest page);

    @Query("select status, count(*) as orders from orders group by status order by status")
    List<StatusCount> countsByStatus();

    @Query("select sum(total) from orders where status = :status")
    Optional<BigDecimal> totalFor(Order.Status status);

    @Query("select count(*) from orders where :tag = any(tags)")
    long countTagged(String tag);

    @Query("update orders set status = 'SHIPPED', version = version + 1 where id = any(:ids) and status = 'PAID'")
    int ship(List<UUID> ids);

    record Summary(UUID id, Order.Status status, BigDecimal total) {
    }

    record StatusCount(Order.Status status, long orders) {
    }

    /** Read by select(Buyer.class): one column of Order, by name. */
    record Buyer(String customerEmail) {
    }
}
