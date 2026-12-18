package dev.blackmarlin.bench.data.marlin;

import dev.blackmarlin.bench.data.Database;
import dev.blackmarlin.bench.data.Status;
import dev.blackmarlin.bench.data.Store;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Slice;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** marlin-data: the generated repository, created as the wiring would. */
public final class MarlinStore implements Store {

    private final Db db = Db.builder().url(Database.URL).user(Database.USER).password(Database.PASSWORD)
        .poolSize(Database.POOL_SIZE).build();
    private final MarlinOrders orders = new MarlinOrders_Impl(db);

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
        return orders.insert(draft(0));
    }

    @Override
    public Object insertBatch(int rows) {
        List<MarlinOrder> batch = new ArrayList<>(rows);
        for (int i = 0; i < rows; i++) {
            batch.add(draft(i));
        }
        return orders.insertAll(batch);
    }

    @Override
    public Object updateTotal(UUID id) {
        MarlinOrder order = orders.getById(id);
        return orders.update(order.withTotal(order.total().add(BigDecimal.ONE)));
    }

    @Override
    public Object keysetTwoPages() {
        Slice<MarlinOrder> first = orders.select().where(MarlinOrder_.status.eq(Status.PAID))
            .orderBy(MarlinOrder_.createdAt.desc()).slice(50, null);
        return orders.select().where(MarlinOrder_.status.eq(Status.PAID))
            .orderBy(MarlinOrder_.createdAt.desc()).slice(50, first.next());
    }

    private static MarlinOrder draft(int i) {
        return new MarlinOrder(null, "draft" + i + "@example.com", Status.DRAFT, new BigDecimal("9.99"), 0, null, null);
    }

    @Override
    public void close() {
        db.close();
    }
}
