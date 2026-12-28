-- The orders of the data and queries suites (ADR 0088): 100,000, a quarter of them PAID, newest
-- first by id. The data suite runs this again before each app, so each starts on the same rows.
-- New orders get ids after the seeded ones.
TRUNCATE orders RESTART IDENTITY;
INSERT INTO orders (id, customer_id, status, total, version, created_at)
SELECT i, 1 + i % 1000, (ARRAY['NEW', 'PAID', 'SHIPPED', 'CANCELLED'])[1 + i % 4], (i % 1000) + 0.99, 0,
       timestamptz '2026-12-01 00:00:00+00' - make_interval(secs => i)
FROM generate_series(1, 100000) AS i;
SELECT setval(pg_get_serial_sequence('orders', 'id'), 100000);
ANALYZE orders;
