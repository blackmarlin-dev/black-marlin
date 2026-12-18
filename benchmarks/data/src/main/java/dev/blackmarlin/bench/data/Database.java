package dev.blackmarlin.bench.data;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** The benchmark database: the table, its index, 100,000 seeded rows and sample ids. */
public final class Database {

    public static final String URL = env("BENCH_DB_URL");
    public static final String USER = env("BENCH_DB_USER");
    public static final String PASSWORD = env("BENCH_DB_PASSWORD");
    public static final int POOL_SIZE = 10;
    static final int ROWS = 100_000;

    private Database() {
    }

    /** Creates and seeds the table once; later forks reuse it. */
    public static void prepare() {
        try (Connection c = DriverManager.getConnection(URL, USER, PASSWORD); Statement s = c.createStatement()) {
            s.execute("""
                create table if not exists bench_orders (
                    id uuid primary key,
                    customer_email text not null,
                    status text not null,
                    total numeric(12, 2) not null,
                    version bigint not null,
                    created_at timestamptz not null,
                    updated_at timestamptz not null)""");
            s.execute("create index if not exists bench_orders_status_created on bench_orders (status, created_at desc, id desc)");
            try (ResultSet r = s.executeQuery("select count(*) from bench_orders where status <> 'DRAFT'")) {
                r.next();
                if (r.getLong(1) == 0) {
                    s.execute("""
                        insert into bench_orders
                        select gen_random_uuid(), 'customer' || i || '@example.com',
                               (array['NEW', 'PAID', 'SHIPPED', 'CANCELLED'])[1 + i % 4],
                               (i % 1000) + 0.99, 0, now() - make_interval(secs => i), now()
                        from generate_series(1, """ + ROWS + ") i");
                    s.execute("analyze bench_orders");
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Can't prepare the benchmark database at " + URL + ": " + e.getMessage(), e);
        }
    }

    /** Ids of seeded rows, for reads and updates. */
    public static UUID[] sampleIds(int count) {
        List<UUID> ids = new ArrayList<>();
        try (Connection c = DriverManager.getConnection(URL, USER, PASSWORD); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("select id from bench_orders where status <> 'DRAFT' order by id limit " + count)) {
            while (r.next()) {
                ids.add(r.getObject(1, UUID.class));
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return ids.toArray(UUID[]::new);
    }

    private static String env(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " isn't set. Run benchmarks/data/run.sh, which starts Postgres and sets it.");
        }
        return value;
    }
}
