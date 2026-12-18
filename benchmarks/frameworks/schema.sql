-- The table every app reads: 10,000 rows with a random number each, like TechEmpower's World.
CREATE TABLE world (
    id            integer PRIMARY KEY,
    random_number integer NOT NULL
);
INSERT INTO world (id, random_number)
SELECT i, 1 + floor(random() * 10000)::int FROM generate_series(1, 10000) AS i;
ANALYZE world;
