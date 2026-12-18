package dev.blackmarlin.bench.data.jdbc;

import dev.blackmarlin.bench.data.Database;
import dev.blackmarlin.bench.data.Status;
import dev.blackmarlin.bench.data.Store;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Ids;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;
import java.util.UUID;

/** The baseline: SQL and row mapping written by hand on the same Db and pool marlin-data uses. */
public final class JdbcStore implements Store {

    private static final String COLUMNS = "id, customer_email, status, total, version, created_at, updated_at";

    /** A row, mapped by column position. */
    public record Row(UUID id, String customerEmail, String status, BigDecimal total, long version, Instant createdAt,
                      Instant updatedAt) {
    }

    private final Db db = Db.builder().url(Database.URL).user(Database.USER).password(Database.PASSWORD)
        .poolSize(Database.POOL_SIZE).build();

    private static Row map(ResultSet r) throws SQLException {
        return new Row(r.getObject(1, UUID.class), r.getString(2), r.getString(3), r.getBigDecimal(4), r.getLong(5),
            r.getObject(6, OffsetDateTime.class).toInstant(), r.getObject(7, OffsetDateTime.class).toInstant());
    }

    @Override
    public Object findById(UUID id) {
        return db.queryOne("select " + COLUMNS + " from bench_orders where id = ?", JdbcStore::map, id).orElseThrow();
    }

    @Override
    public Object newestPaid() {
        return db.query("select " + COLUMNS + " from bench_orders where status = ? order by created_at desc, id desc limit 50",
            JdbcStore::map, "PAID");
    }

    @Override
    public Object insertOne() {
        return db.queryOne("insert into bench_orders (" + COLUMNS + ") values (?, ?, ?, ?, 0, now(), now()) returning " + COLUMNS,
            JdbcStore::map, Ids.uuidV7(), "draft@example.com", Status.DRAFT.name(), new BigDecimal("9.99")).orElseThrow();
    }

    @Override
    public Object insertBatch(int rows) {
        StringJoiner values = new StringJoiner(", ");
        List<Object> params = new ArrayList<>(rows * 4);
        for (int i = 0; i < rows; i++) {
            values.add("(?, ?, ?, ?, 0, now(), now())");
            params.add(Ids.uuidV7());
            params.add("draft" + i + "@example.com");
            params.add(Status.DRAFT.name());
            params.add(new BigDecimal("9.99"));
        }
        return db.query("insert into bench_orders (" + COLUMNS + ") values " + values + " returning " + COLUMNS,
            JdbcStore::map, params.toArray());
    }

    @Override
    public Object updateTotal(UUID id) {
        Row row = (Row) findById(id);
        return db.queryOne("update bench_orders set total = ?, version = version + 1, updated_at = now()"
                + " where id = ? and version = ? returning " + COLUMNS,
            JdbcStore::map, row.total().add(BigDecimal.ONE), id, row.version()).orElseThrow();
    }

    @Override
    public Object keysetTwoPages() {
        String sql = "select " + COLUMNS + " from bench_orders where status = ? order by created_at desc, id desc limit 50";
        List<Row> first = db.query(sql, JdbcStore::map, "PAID");
        Row last = first.getLast();
        return db.query("select " + COLUMNS + " from bench_orders where status = ? and (created_at, id) < (?, ?)"
            + " order by created_at desc, id desc limit 50", JdbcStore::map, "PAID", last.createdAt(), last.id());
    }

    @Override
    public void close() {
        db.close();
    }
}
