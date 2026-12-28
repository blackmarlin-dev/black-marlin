-- What the queries suite's two routes must answer (ADR 0088), straight from SQL: run.sh compares
-- every app's JSON with these.
\o build/expected-query-orders.json
SELECT coalesce(json_agg(r), '[]') FROM (
    SELECT o.id, o.total, c.name AS customer, o.created_at AS "createdAt"
    FROM orders o JOIN customers c ON c.id = o.customer_id
    WHERE o.status = 'PAID' AND c.country = 'NG'
    ORDER BY o.created_at DESC, o.id DESC
    LIMIT 50) r;
\o build/expected-query-report.json
SELECT coalesce(json_agg(r), '[]') FROM (
    SELECT c.id AS "customerId", c.name AS customer, count(o.id) AS orders, sum(o.total) AS total
    FROM orders o JOIN customers c ON c.id = o.customer_id
    WHERE o.status = 'PAID' AND c.country = 'NG'
    GROUP BY c.id, c.name
    ORDER BY sum(o.total) DESC, c.id
    LIMIT 20) r;
