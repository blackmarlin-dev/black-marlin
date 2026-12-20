# 0041. Indexes, unique values and many-to-many in marlin-data, and what Postgres features come later

**Status:** accepted; built · **Date:** 2026-12-20 · **Builds on:** [0014](0014-compile-time-data-layer.md)

## Context
An entity says which columns it has, but not which indexes or unique rules the table needs.
Those live only in hand-written migrations, so:

- Nothing checks that the index a query relies on exists. A missing one is found in production,
  as a slow query.
- `marlin g migration` drafts tables, columns and the foreign keys result shapes need, but no
  other indexes or unique constraints.
- A unique violation answers 409 with "A user with this id or another unique value already
  exists". It doesn't say which field, so a sign-up form can't point at the email.
- Many-to-many needs an entity for the join table (`OrderTag`) and a shape one level deeper,
  even when the join table holds nothing but the two keys.

People coming from JPA also ask for `@Index`, `@Unique` and `@JoinTable`. Beyond that, they ask
for Postgres features JPA and Panache don't cover without native SQL or extra libraries:
aggregates in the query builder, pgvector, PostGIS, and stored functions and procedures. This ADR
builds the first group now and records the order for the rest.

## Decision
- **`@Index` and `@Unique`** describe the table's indexes on the record, by component name, so a
  misspelt name fails the build:
  ```java
  @Table("users")
  @Index({"tenantId", "createdAt desc"})                       // several columns, with order
  @Index(value = "email", unique = true, where = "deleted_at is null")   // partial
  @Index(value = "tags", using = Index.Using.GIN)               // arrays and jsonb
  @Unique({"tenantId", "handle"})                              // unique across two columns
  public record User(@Id UUID id, @Unique String email, @Index UUID teamId, String handle,
                     UUID tenantId, List<String> tags, Instant createdAt, @DeletedAt Instant deletedAt) {}
  ```
  - On a component, `@Index` and `@Unique` cover that one column. On the record, both repeat and
    take several components.
  - Each annotation takes `name`. The default name follows Postgres's own pattern:
    `users_team_id_idx`, `users_email_key`.
  - `using` takes `BTREE` (the default), `HASH`, `GIN`, `GIST` and `BRIN`. `where` makes a partial
    index, in SQL, as Postgres writes it.
  - On a soft-delete entity, `@Unique` warns when it has no `where`: deleted rows would still
    hold their values. The warning suggests `where = "deleted_at is null"`.
- **The build checks them against the snapshot.** `marlin db sync` records every index: its
  columns or expressions, `unique`, the method, sort order and predicate. With a snapshot:
  - an index the record declares and the table lacks fails the build: "users needs the index
    (tenant_id, created_at desc). Run `marlin g migration` to draft it, or remove the @Index.";
  - one that exists with another method, order, uniqueness or predicate fails the same way;
  - indexes the table has and the record doesn't declare are fine, since migrations can hold
    more. `marlin g migration --list-undeclared` lists them for anyone tidying up.
  - Predicates are compared as Postgres prints them, ignoring case, spaces and brackets.
  - Without a snapshot, the declarations aren't checked, as with other schema checks.
- **`marlin g migration` drafts them**: `create index` or `create unique index`, with the method,
  order and predicate. A comment notes `concurrently` for large tables, which Flyway must run
  outside a transaction.
- **Unique violations name the field.** When a 23505 comes from an index the record declares,
  the 409 problem says so, with the field: "A user with this email already exists", and
  `fields: { email: "is already taken" }`. The TypeScript client's `ApiError` already reads
  `fields`, so a form can show it next to the input. Undeclared constraints keep today's message.
- **`@Unique` counts for relations.** A one-row shape component keyed on the related table needs
  that key to be unique. Without a snapshot it's checked while loading today; a declared
  `@Unique` on that column now lets the build accept it.
- **Many-to-many through a join table without an entity:**
  ```java
  public record OrderView(Order order, @Via(table = "order_tags") List<Tag> tags) {}
  ```
  - The build finds the join table's two foreign keys in the snapshot. Without a snapshot, or
    when that's ambiguous, `@Via(table = "order_tags", from = "order_id", to = "tag_id")` names
    them.
  - It costs one query for the component, however many orders: the tags joined to `order_tags`
    where `order_id = any(?)`. That's the only join, so rows aren't multiplied.
  - Reading only. Links are added and removed with an entity for the join table or a `@Query`,
    keeping the rule of no cascading writes.

## Consequences
- The indexes a feature relies on sit next to the entity and are checked on every build. A
  forgotten migration fails before it reaches production.
- Sign-up and edit forms can show "already taken" on the right field without catching
  exceptions.
- Simple many-to-many reads need no extra entity or nesting.
- The snapshot grows to describe every index. Projects must run `marlin db sync` again after
  upgrading before the new checks run; until then the build says so instead of failing them.

## Not doing now (later, in this order)
These are on the roadmap's Later list. Each gets its own ADR, or a phase of this one, when it's
picked up:

1. **More in `select()`:**
   - projections and aggregates into records (`group by`, `sum`, `count` per group);
   - conditions on related rows as `exists` subqueries (`Order_.customer.has(Customer_.country.eq("NG"))`);
   - Postgres operators: array contains and overlap, jsonb `@>` and paths, `ilike`, full-text
     search with `tsvector`.
   Until then, a full-SQL `@Query` does all of these and is checked against Postgres at build time.
2. **pgvector:** `@Vector(dimensions = 1536) float[]` components, `nearest(...)` ordering by
   cosine, L2 or inner-product distance, HNSW and IVFFlat indexes, and the extension drafted by
   `marlin g migration`. With marlin-ai's embeddings, this makes retrieval-augmented generation
   possible without another library.
3. **PostGIS:** a built-in `GeoPoint` record (no JTS dependency), `within(point, meters)`,
   ordering by distance, GiST indexes; other shapes after points.
4. **Functions and procedures:** typed calls (`@Call("refresh_totals")`) checked against the
   signatures `marlin db sync` records, since Postgres can't prepare a `CALL`. Functions that
   return rows already work through `@Query("select * from fn(?)")`.
5. **Composite primary keys.**

**Triggers stay in migrations.** Trigger logic written in annotation strings would be hard to
read, review and test, and `@UpdatedAt` and `@Version` already cover the usual cases. Later, the
snapshot can record triggers so the build and the Dev UI show them.

## Phases
One step: `@Index` and `@Unique` with their checks (and a failing-build test for each), the
snapshot's indexes, the migration drafts, named unique violations, `@Via(table)` many-to-many,
and the guide.

## As built
- `@Index` and `@Unique` repeat through nested `List` containers (`@Index.List`), and go on the
  record or a component. The processor reads them in `Indexes`; `SchemaCheck` compares them with
  the snapshot. Each check has a failing-build test in `IndexesTest`.
- Beyond the checks above, the build rejects `desc` on an index method that keeps no order, a
  name Postgres would fold or longer than 63 characters (a default name that long asks for
  `name`), two indexes with one name, and an index on an `@Encrypt` component.
- The snapshot's `indexes` lists every index but the primary key: key columns (an expression's
  text for expression indexes, without `include` columns), `descending`, `unique`, the access
  method and the predicate, as `pg_get_indexdef` and `pg_get_expr` print them. `unique` stays as
  it was, for older processors.
- A declared index matches the one with its name, or else any index with the same columns,
  order, uniqueness, method and predicate. The 409 then uses the name the database has.
- `marlin g migration` drafts `create [unique] index name on table [using m] (...) [where ...]`,
  after the `create table` for a new table, and `drop index` then `create` for one declared
  differently. `--list-undeclared` reads a list the draft build writes next to the draft
  (`draft.sql.undeclared`), for the tables of the checked records.
- The named 409 is a `ValidationException` with status 409, so it renders `errors` like a 400.
  `ValidationException` gained that constructor; HTTP keeps its status, and gRPC answers
  `ALREADY_EXISTS` with the fields as `BadRequest` details. Undeclared constraints keep the
  generic message.
- Many-to-many loads `select t.*, j.<from> as marlin_via_key from <target> t join <join> j on
  j.<to> = t.id where j.<from> = any(?)` (with the target's soft-delete and tenant filters), and
  groups rows by that key. A shape built around the related record (`List<TagUse>`) works too,
  and so does the reverse direction.
