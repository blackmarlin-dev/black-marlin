---
title: Schema checks
---

# Schema checks

`marlin db sync` applies your migrations to a throwaway Postgres in Docker, in the order Flyway
uses, and writes the resulting schema to `db/schema.json`. The first run also adds a block to
`build.gradle.kts` (marked `// marlin:db-schema`) that passes the file to the annotation
processor. From then on the build checks every `@Table` record against it:

```text
Order.java:18: error: Order.customerEmail maps to column customer_email, which orders
  doesn't have. Did you mean customer_mail? Name the column with @Column("..."), or add it
  in a new migration and run `marlin db sync`.
```

| Check | Fails when |
| --- | --- |
| Table and columns | `@Table` or a component's column isn't in the schema (the closest name is suggested) |
| Types | The Java type can't hold the column's values: `BigDecimal` on `double precision`, `Instant` on `timestamp` without time zone |
| Nulls | A primitive (`int`, `long`) maps to a column that allows null |
| Required columns | A `NOT NULL` column with no default has no component, so every insert would fail |
| The id | `@Id` isn't the table's single-column primary key, or a `Long` id has no identity or default |
| `@Version` | Its column allows null |
| Generated columns | A component maps to a `generated always as` column, which inserts can't write, without `@Column(insertable = false, updatable = false)` |
| `@Column` | `nullable = true` on a `NOT NULL` column; a column shorter than `length`, or a `numeric` with another scale or fewer digits than `precision`; a `columnDefinition` of another type; `insertable = false` on a `NOT NULL` column with no default. A different `comment` is a warning |
| Postgres enums | A column is a `create type ... as enum`; marlin-data stores enums as text, so use text with a check constraint |
| Stored codes | An enum with numeric `@Stored` values maps to a text column, or one with text values maps to a number column |
| Indexes | An `@Index` or `@Unique` the table lacks, or has with other columns, order, method, uniqueness or predicate (predicates compared as Postgres prints them, ignoring case, spaces and brackets) |

A snapshot written before indexes were recorded skips the index checks with a warning until you
run `marlin db sync` again; one written before column sizes and comments were recorded skips
those `@Column` checks the same way.

## `@Query` SQL

During the same sync, Postgres prepares every `@Query` with the parameter types the app sends
(a `String` goes as `character varying`, an `Instant` as `timestamp with time zone`) and
describes what it returns. The answers go into `db/schema.json`, and the build reports them at the
method:

```text
OrdersRepository.java:32: error: The @Query on OrdersRepository.since fails in Postgres:
  operator does not exist: timestamp with time zone > character varying. ... Parameters
  are sent as :since character varying. Fix the SQL, or give a parameter the Java type of
  what it's compared with, then run `marlin db sync`.
```

- SQL Postgres rejects: a misspelled column (with Postgres' "Perhaps you meant" hint), a
  missing table, or a parameter whose Java type doesn't fit where it's used.
- Optional filters such as `(:name is null or name = :name)`: a null is sent without a type, so
  Postgres can't tell what `:name is null` compares. The sync prepares the query a second time
  as a null would arrive, and the build asks for a cast: `:name::text is null`.
- Results: the columns must cover the entity or the record's components by name (`as
  customer_email`, or `@Column` on the component), and their types must fit. `count(*)` is a
  `bigint`, so it reads into a `long`.

The short form (`@Query("status = :status")`) is checked as the select it becomes. Adding or
changing a `@Query` without a sync fails the build until you run `marlin db sync`, which compiles
the app first to read the queries.

Commit `db/schema.json`. The build doesn't need Docker or a database, and CI checks the same
snapshot. It records each migration's SHA-256, so adding, changing or removing a migration
without running `marlin db sync` fails the build:

```text
error: db/schema.json is out of date: V7__add_refunds.sql is new. Run `marlin db sync`,
  then commit db/schema.json.
```

Sync runs the Postgres your app runs. Without `--image`, it takes the image your tests use
(`marlin.test.postgres.image`), then the Postgres image in your compose file (in the app's folder
or a folder above it, up to the repository root), then `postgres:17-alpine`. Images built on
Postgres count, such as `pgvector/pgvector:pg16` or `postgis/postgis`, so migrations that create
their extensions work. The summary names the image and where it came from:

```text
Wrote db/schema.json: 26 tables from 7 migrations (postgres:16, from ../compose.yaml).
```

Without `db/schema.json` nothing is checked, and the build works as it always has.

## Drafting migrations

Change the records first, then let Black Marlin write the SQL:

```bash
marlin g migration add_order_priority
```

With `db/schema.json` in the project, this compiles the app once with the schema checks turned
into SQL, so the draft fixes exactly what the build would report:

| The build would report | The draft writes |
| --- | --- |
| A table that doesn't exist | `create table`, with `primary key`, `not null`, defaults for `@Version` and timestamps, and a check listing an enum's values (its `@Stored` codes when it has them, in `smallint` when they're numbers) |
| A missing column | `alter table ... add column`, with a value for rows that already exist (`0`, `''`, `false`, `now()`, an enum's first value), or a comment when there's no sensible one |
| A column type that doesn't fit | `alter column ... type ... using` |
| A Postgres enum column | a change to `text` with a check |
| A primitive on a nullable column | `set not null` |
| A database-generated id without a default | an identity column that starts after the highest id |
| A `NOT NULL` column the record doesn't map | `drop not null`, with the `drop column` alternative in a comment |
| An `@Column` the column doesn't match | `drop not null`, a wider `character varying` or `numeric`, the type `columnDefinition` starts with, or `comment on column`. New tables and columns take the size, the definition and the comment |
| A foreign key a result shape needs | the key, with an index for a `List` |
| A declared `@Index` or `@Unique` the table lacks | `create [unique] index`, with its method, order and predicate; one declared differently is dropped and created again. A comment suggests `create index concurrently`, in a migration of its own, for large tables |

```sql
-- add_order_priority
-- Drafted by `marlin g migration` from the difference between the @Table records and db/schema.json.
-- ...

-- Order.priority: rows that already exist get 0.
alter table orders add column priority integer not null default 0;
```

Columns are `NOT NULL` unless the component has `@Column(nullable = true)` or an annotation
named `Nullable` (JSpecify's, Jakarta's or your own). A primitive never holds null. Read the draft before you commit it: it
never drops a column or a table, and it doesn't write indexes other than the declared ones, or
foreign keys other than those shapes need. Then run `marlin db sync`, which applies it to a throwaway database,
and build. When the records already match, the migration is written empty for your own SQL, as
it is with `--empty` or without a snapshot. Problems a migration can't fix, such as an `@Id` that
isn't the primary key, still fail with their usual message.

## Testing

The checks run in every build, so CI needs no database and no Docker for them: it reads the
committed `db/schema.json`. The tests still apply the migrations to a real Postgres (see
[testing](../overview/testing.md#a-database-in-tests)).

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| `ddl-auto: validate`, at startup | `prisma migrate diff`, run by hand; TypeORM has no check | Every `@Table` record checked against `db/schema.json`, when you build |
| Native queries fail when they run | Raw SQL fails when it runs | `@Query` SQL prepared by Postgres during `marlin db sync`, and reported at the method |
| Writing Flyway SQL by hand | `migration:generate`, or `prisma migrate dev` | `marlin g migration` drafts SQL, which you read and commit |

## Related pages

- [Migrations](migrations.md): the files `marlin db sync` applies
- [Entities](entities.md): the records it checks
- [Queries](queries.md#query): the `@Query` methods it checks
