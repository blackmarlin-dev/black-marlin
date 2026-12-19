# 0030. Enum values stored as codes

**Status:** accepted, built · **Date:** 2026-12-19

## Context
marlin-data stores an enum as its constant's name in a `text` column, with a check constraint the
migration draft writes (ADR 0014). Apps often need something else: a column that already holds
`P`/`S`/`D`, a schema shared with another system, or short numbers in a large table. Renaming a
constant should also not mean rewriting every row.

What others do:
- JPA's `@Enumerated(STRING | ORDINAL)` on each field. `ORDINAL` stores the position, so adding a
  constant in the middle silently changes what stored rows mean. Codes need an
  `AttributeConverter` per enum, found at runtime and not checked against the schema.
- Hibernate 6 adds `@JdbcTypeCode(SqlTypes.NAMED_ENUM)` for Postgres enum types, which marlin-data
  doesn't use (text with a check is easier to change).
- jOOQ and MyBatis use converters or type handlers, also per column.

marlin-data writes the mapping code at build time and checks it against `db/schema.json`, so the
stored values can be checked too, if the build can see them.

## Decision

### S1. `@Stored` on each constant
```java
public enum OrderStatus {
    @Stored("P") PENDING("Waiting for payment"),
    @Stored("S") SHIPPED("In transit"),
    @Stored("D") DELIVERED("Completed");
    ...
}
```
- The mapping belongs to the enum, not to each entity component: every table, query parameter
  and migration stores the same values. An entity component has nothing extra.
- On the constant, because an annotation processor can read annotations on enum constants but not
  their constructor arguments. A `code` field the enum already has can stay; the build doesn't
  read it.
- Values that are all whole numbers (`@Stored("1")`) are stored as numbers: `smallint` in a
  draft, bound as `int`. Anything else is text.
- No position-based storage. Numbers are written next to each constant, so adding one never
  changes the others.
- Enums without `@Stored` are stored by name, as now.
- `@Retention(CLASS)`: the build reads it, nothing at runtime does.

### S2. Generated mapping
For each enum with `@Stored`, the processor writes `<Enum>_Stored` next to it, with
`code(E)` and `of(code)` as `switch` statements. A value the enum doesn't have fails with the
column, the value and the fix. Generated repositories use it for:
- columns read and written on insert, update and upsert;
- query method and `@Query` parameters, including lists (`= any(?)`);
- `select()` conditions and keyset cursors (`Property` gets an encoder).

Hand-written `Db` calls bind enums by name, as before; the docs say to pass
`OrderStatus_Stored.code(status)` there. Db can't find the mapping without reflection.

JSON is separate: responses keep the constant's name unless the app uses Jackson's `@JsonValue`.

### S3. Build checks
- Some constants have `@Stored` and others don't: the build names the constants missing it.
- Two constants with the same value: the build names both.
- A blank value fails.
- With `db/schema.json`: a numeric enum on a text column, or a text enum on a numeric one, fails
  and says which to change. The snapshot doesn't record check constraints, so the values a
  constraint allows aren't compared.
- An enum from a library gets its `<Enum>_Stored` in the app when the library has none.

### S4. Migrations
`marlin g migration` drafts `check (status in ('P', 'S', 'D'))` (or `smallint` with numbers) for
new tables and columns. Converting a column that holds names needs the old constraint's name and
the rows' values, which the snapshot doesn't have; the data guide gives the SQL to adapt.

### Order
One step: the annotation in marlin-data, the generator and checks in the processor, the draft,
docs, processor failing-build tests and tests/data on Postgres.

## Not doing
- Per-component choices (`@Enumerated` style). One enum, one stored form.
- Postgres `create type ... as enum`. Text or numbers with a check stay easier to change.
- Storing codes for enums inside `@Json` values; Jackson's annotations already cover that.

## Consequences
- An app can map an existing schema's codes without converters, and the build checks them.
- `<Enum>_Stored` classes appear in generated sources, readable like the repositories.
- Raw `Db` queries with `@Stored` enums need `code(...)`; the data guide says so where it shows
  `Db`.

## As built
- **S1** is `dev.blackmarlin.data.Stored` (`@Retention(CLASS)`, on fields, so on enum constants).
  Values matching `-?(0|[1-9][0-9]{0,8})` on every constant make the enum numeric (`Integer`,
  `smallint`); anything else is text.
- **S2** is `StoredEnums` in the processor. It writes `<Enum>_Stored` (nested enums join their
  outer names: `Ticket_State_Stored`) with `CODES`, `code(E)`, `codes(Collection)` for arrays,
  `of(code)` and `read(ResultSet, String | int)`, whose failure is a `DataException` naming the
  column. It's generated once per enum, for any enum with `@Stored` constants and for any library
  enum a repository uses that has no mapping on the classpath yet. Repositories use it in the row
  mapper, inserts, updates, upserts, derived queries (`In` lists as `text[]` or `smallint[]`),
  `@Query` parameters and the metamodel. `Property` takes a binder (`Order_.status` is built with
  `OrderStatus_Stored::code`), which `eq`, `in`, `between` and the other conditions apply, and
  keyset cursors decode their text through it.
- **S3** checks are in `StoredEnums.ensure` (missing, duplicate, blank and space-padded values,
  each naming the constants) and in `SchemaCheck` (a numeric enum on a text column and the
  reverse). Failing-build tests are in `StoredEnumsTest` and `SchemaCheckTest`.
- **S4**: drafts list the codes in the check (`check (state in ('O', 'W', 'C'))`,
  `smallint ... check (priority in (1, 2, 3))`) and use the first code for existing rows. The data
  guide has the SQL to move a column from names to codes.
- `tests/data` covers it on Postgres: rows hold the codes, derived and `@Query` methods, `select()`
  conditions on text and numbers, keyset slices ordered by the code, hand-written `Db` calls through
  the mapping, and an unknown value in a row.
