package dev.blackmarlin.bench.data.jpa;

import dev.blackmarlin.bench.data.Status;
import dev.blackmarlin.bench.data.Store;
import dev.blackmarlin.data.Ids;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.data.domain.ScrollPosition;
import org.springframework.data.domain.Window;
import org.springframework.transaction.support.TransactionTemplate;

/** Spring Data JPA on Hibernate, written the way its reference documentation shows. */
public final class JpaStore implements Store {

    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(JpaConfig.class);
    private final JpaOrders orders = context.getBean(JpaOrders.class);
    private final TransactionTemplate tx = context.getBean(TransactionTemplate.class);

    @Override
    public Object findById(UUID id) {
        return orders.findById(id).orElseThrow();
    }

    @Override
    public Object newestPaid() {
        return orders.findTop50ByStatusOrderByCreatedAtDescIdDesc(Status.PAID);
    }

    @Override
    public Object insertOne() {
        return orders.save(draft(0));
    }

    @Override
    public Object insertBatch(int rows) {
        List<JpaOrder> batch = new ArrayList<>(rows);
        for (int i = 0; i < rows; i++) {
            batch.add(draft(i));
        }
        return orders.saveAll(batch);
    }

    @Override
    public Object updateTotal(UUID id) {
        // Load, change, and let dirty checking write it with the version check at commit.
        return tx.execute(status -> {
            JpaOrder order = orders.findById(id).orElseThrow();
            order.setTotal(order.getTotal().add(BigDecimal.ONE));
            return order;
        });
    }

    @Override
    public Object keysetTwoPages() {
        Window<JpaOrder> first = orders.findFirst50ByStatusOrderByCreatedAtDescIdDesc(Status.PAID, ScrollPosition.keyset());
        return orders.findFirst50ByStatusOrderByCreatedAtDescIdDesc(Status.PAID, first.positionAt(first.size() - 1));
    }

    private static JpaOrder draft(int i) {
        // Ids come from the application, as with marlin-data, so Hibernate can batch the inserts.
        return new JpaOrder(Ids.uuidV7(), "draft" + i + "@example.com", Status.DRAFT, new BigDecimal("9.99"));
    }

    @Override
    public void close() {
        context.close();
    }
}
