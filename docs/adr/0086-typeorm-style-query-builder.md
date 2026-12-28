# 0086. A query builder with TypeORM's syntax, checked at build time

**Status:** Built · **Date:** 2026-12-27 · **Builds on:** [0014](0014-compile-time-data-layer.md), [0085](0085-typed-query-builder.md)

## Context
NestJS developers moving to Java (one of the vision's three audiences) know TypeORM's
`SelectQueryBuilder`:

```ts
const users = await dataSource.getRepository(User)
  .createQueryBuilder("user")
  .leftJoinAndSelect("user.photos", "photo")
  .where("user.name = :name", { name })
  .andWhere("photo.isRemoved = :isRemoved", { isRemoved: false })
  .orderBy("user.id", "DESC")
  .skip(5)
  .take(10)
  .getMany();
```

ADR 0085's typed builder does the same work with generated properties (`User_.name.eq(name)`),
which a NestJS developer has to learn. The user asked for TypeORM's syntax itself, as a separate
API, if it can be had without breaking the design principles. The principle at risk is the third,
**fail the build, not production**: TypeORM's paths and conditions are strings, so a misspelt
property, a missing parameter or a wrong relation fails when the query runs, and a string built
by concatenation can carry SQL injection. The second (no reflection in wiring) isn't at risk: the
generated `TableModel` already maps properties to columns without it.

What decides it is that the annotation processor can read method bodies. javac's Compiler Tree
API (`com.sun.source.util.Trees`, in the `jdk.compiler` module, a supported and final API that
Error Prone and NullAway use) gives a processor the syntax tree of every class it compiles. So
the strings can be checked at build time, as long as they're constants.

## Decision
A second builder in marlin-data with TypeORM's method names, arguments and order, rendering
through ADR 0085's query model. The processor checks every call's strings at build time.

### 1. The syntax
```java
List<User> found = users.createQueryBuilder("user")
    .where("user.name = :name", Map.of("name", name))
    .andWhere("user.createdAt > :since", Map.of("since", since))
    .orderBy("user.id", "DESC")
    .skip(5)
    .take(10)
    .getMany();
```

| TypeORM | Here |
| --- | --- |
| `repository.createQueryBuilder("user")` | The same, on every repository |
| `dataSource.createQueryBuilder().select("user").from(User, "user")` | `db.createQueryBuilder().select("user").from(User.class, "user")` |
| `{ name }` | `Map.of("name", name)`; `.setParameter("name", name)` and `.setParameters(map)` as in TypeORM |
| `where`, `andWhere`, `orWhere`, `new Brackets(qb => ...)` | The same, with a lambda: `new Brackets(qb -> qb.where(...).orWhere(...))` |
| `:name`, `:...ids` (a list) | The same |
| `innerJoin`, `leftJoin`, `innerJoinAndSelect`, `leftJoinAndSelect` | The same names and arguments |
| `select`, `addSelect`, `groupBy`, `addGroupBy`, `having`, `andHaving` | The same |
| `orderBy`, `addOrderBy`, `skip`, `take`, `limit`, `offset`, `distinct` | The same |
| `setLock("pessimistic_write")`, `setOnLocked("skip_locked")` | The same strings |
| `withDeleted()` | The same |
| `getMany`, `getOne`, `getOneOrFail`, `getManyAndCount`, `getCount`, `getExists` | The same names; `getOne` returns `Optional<User>`, since Java has no `User \| null` |
| `getRawMany`, `getRawOne` | `List<Map<String, Object>>` and `Optional<Map<String, Object>>`, keyed `user_name` as TypeORM keys them |
| `update(User).set({...}).where(...).execute()`, `delete()`, `softDelete()`, `restore()` | The same, with `Map.of(...)` for `set` |
| `getSql()`, `getQueryAndParameters()` | The same |

### 2. The one difference: joined rows go into a record
TypeORM's `leftJoinAndSelect("user.photos", "photo")` fills `user.photos`. A marlin-data entity is
a record with no relation fields (ADR 0014: no lazy loading, no object graph), so there's nowhere
to put them. The joined rows go into a result shape, the record marlin-data already uses for
relations, named at the end:

```java
public record UserWithPhotos(User user, List<Photo> photos) {}

List<UserWithPhotos> found = users.createQueryBuilder("user")
    .leftJoinAndSelect("user.photos", "photo")
    .where("photo.isRemoved = :removed", Map.of("removed", false))
    .getMany(UserWithPhotos.class);
```

- `"user.photos"` is the relation the shape names: `photos` is a `List<Photo>` component, joined
  through the foreign key ADR 0014's shapes already resolve. The build checks that each
  `...AndSelect` has a matching component, and the other way round.
- `getMany()` without a class, after an `...AndSelect`, fails the build: "leftJoinAndSelect
  loads user.photos, but getMany() returns User, which has nowhere to put them. Name a record:
  getMany(UserWithPhotos.class), with a List<Photo> photos component; or use leftJoin to filter
  without loading."
- A partial `select("user.id", "user.name")` returns rows with `getRawMany()`, or a record with
  `getMany(UserName.class)`, matched by name and type as in ADR 0085.

### 3. Checked at build time
For each call on a query builder, the build reads the arguments and checks them against the
generated metamodel:

- **Strings are constants.** A path, condition, `select` or `orderBy` argument must be a literal or
  a `static final` constant. Anything else fails: "where() takes a constant string, so the build
  can check it and no value can change the SQL. Put values in parameters:
  .where("user.name = :name", Map.of("name", name))." Conditional queries add constant
  fragments: `if (name != null) qb.andWhere("user.name = :name", Map.of("name", name));`.
- **Aliases and properties exist.** `user.nmae` fails with the closest property; an alias used
  before its `createQueryBuilder` or join fails naming the aliases in scope.
- **Relations exist.** `user.photos` must be a relation the foreign keys give, with the
  candidates named when it isn't.
- **Parameters match.** With a `Map.of(...)` literal, every `:name` needs a key and every key a
  `:name`; `:...ids` needs a collection. Parameters set elsewhere are checked when the query runs.
- **The SQL holds up.** A condition is parsed as a SQL expression over properties and parameters
  (comparisons, `and`, `or`, `not`, `in`, `like`, `ilike`, `between`, `is [not] null`, and the
  functions Postgres has, such as `lower()`), so a syntax error is a build error. With
  `db/schema.json`, `marlin db sync` checks each builder whose chain is a single statement against
  Postgres, as it checks `@Query`.
- **Values have the property's type.** Where the map literal's value type is known,
  `Map.of("since", "yesterday")` against an `Instant` fails.

### 4. And again when it runs
The same checks run when a query is first built, with the same messages, for what the build
couldn't see: parameters set by `setParameter` in another method, and code compiled by a compiler
without the Tree API (Eclipse's, in some IDEs), or a build without `-Xplugin:Marlin` (section 6).
The Gradle build of a generated app, which uses javac with the flag, always checks.
The tenant and soft-delete filters are added to every table in the query, joined ones included.

### 5. Where it lives
In marlin-data, beside `select()`, rendering through ADR 0085's query model, so both builders
produce the same SQL, the same query budgets and the same Dev UI timeline. It costs nothing until
called: no metamodel is built for it at startup, since it reads the `TableModel`s that exist.

### 6. How the build reads method bodies
A javac plugin in the marlin-processor jar, `QueryChecks`, registered as
`com.sun.source.util.Plugin` and turned on with `-Xplugin:Marlin`. It waits for javac's
`ANALYZE` event, so every expression has its type, and reports through `Trees.printMessage`,
which fails the build at the call.

The annotation processor can't do it itself: Gradle wraps the `ProcessingEnvironment` of an
incremental processor, which marlin-processor is, and `JavacTask.instance(...)` refuses the
wrapper. Unwrapping it would take reflection; the plugin needs none, and gets a `JavacTask`
directly. Generated apps pass the flag to `compileJava`; this repository's build passes it
wherever marlin-processor is on the processor path. ADR 0085's checks run in it too.

## Plan
Before launch, after ADR 0085 phase 1 (the query model), with the code reading first (the user
asked for it before ADR 0085's later phases, so their checks can fail the build too):
1. **Reading method bodies:** the plugin in section 6, with its first check, a relation path used
   without its join on a `select()` chain (ADR 0085), and a failing-build test.
2. **The builder and runtime checks:** the API in section 1, shapes in section 2, rendering, and
   the runtime checks; its tests run on Postgres in `tests/data`.
3. **Build-time checks of the builder:** each check in section 3 in the plugin, with a
   failing-build test, and `marlin db sync` checking whole chains.

The docs get a page, "Query builder (TypeORM syntax)", and the NestJS comparison pages point to
it.

## Not doing
- Filling relation fields on entities (section 2), or TypeORM's `@OneToMany`-style relation
  decorators: relations come from foreign keys and result shapes.
- Strings built at runtime. TypeORM allows `"user." + field`; here that's a build error, with
  `orderBy(Sort)` (ADR 0014) for sorting by a request's field.
- `subQuery()` returning a string to splice into another builder: subqueries go through
  `.where("user.id IN " + ...)` in TypeORM, which section 3 refuses; use ADR 0085's typed
  `in(select)` or `@Query`.
- TypeORM's `EntityManager`, `getRepository` and entity listeners: repositories stay marlin-data's.

## Consequences
- A NestJS developer writes the query builder they know and gets errors at build time that
  TypeORM gives at runtime, if at all, and no way to concatenate SQL into it.
- Two builders for one job: the docs present the typed one first, and this one for teams that
  want TypeORM's syntax. Both render through one model, so there's one set of SQL bugs.
- The processor jar gains a javac plugin, on javac's Tree API. It's part of every JDK Marlin supports;
  under another compiler the checks move to runtime instead of failing.

## Phase 1 as built (2026-12-28)
- `QueryChecks` (section 6), checking `select()` chains written in one expression: a path's
  property used in `where` or `orderBy` without the path's `join` or `leftJoin` fails the build
  with the runtime check's message. A chain that starts from a variable, or a condition held in
  one, is left to the runtime check.
- `-Xplugin:Marlin` in the `marlin new` and workspace templates (on `compileJava`; tests compile
  without the processor) and in this repository's build; the processor tests compile with it.

## Phase 2 as built (2026-12-28)
- `createQueryBuilder(alias)` is a default method of `CrudRepository`, returning a
  `QueryBuilder<T>`. Each terminal builds a new `select()` from the repository, so the SQL,
  tenant and soft-delete filters, locks and query log are the typed builder's, and one builder
  can run `getMany()` then `getCount()`. Rows with `getMany()`, `getOne()`, `getManyAndCount()`,
  `getCount()` and `getExists()` run through `Select` itself; `getRawMany()`, `getRawOne()` and
  `getMany(Record.class)` with a `select(...)` or `groupBy(...)` write `select <values>` over
  `Select`'s joins and filters.
- Strings are tokenized when the query runs (`QueryText`): each `alias.property` becomes the
  column reference conditions already hold, each `:name` or `:...names` a bound value, sent as the
  compared property sends it (a stored enum's code); `;`, comments, `?`, `$`, quoted names and
  unknown characters are refused. Several conditions are bracketed and joined in order, as
  TypeORM joins them; a single one isn't.
- Relation paths are looked up by name: `TableModel` gains `relations` (the metamodel's new
  `RELATIONS` list), and each `Relation` keeps the properties its fields create. Joins start from
  the root alias; a path from a joined alias is refused, naming `@Query`.
- Section 2 as built: `...AndSelect` then `getMany(Shape.class)` runs `select().into(shape)`. The
  conditions pick the root rows; the shape then loads all of each row's related rows, as
  `details(rows)` does, not only those that matched, which TypeORM's join would. The docs say
  so. Matching each `...AndSelect` to a shape component is left to phase 3's build check, since
  the runtime has no list of a shape's components without reflection.
- `getManyAndCount()` returns `ManyAndCount<T>(items, count)`; `getQueryAndParameters()` a
  `Query(sql, parameters)`; `execute()` returns the count (TypeORM's `affected`).
- `update()`, `delete()`, `softDelete()` and `restore()` return a `WriteQueryBuilder` that starts
  from the builder's conditions; names in its strings may go without the alias (`"id = :id"`), as
  TypeORM's updates write them. Each needs a `where`; `delete()` on a `@DeletedAt` entity removes
  rows already marked too.
- `setLock` maps `pessimistic_read`, `pessimistic_write`, `pessimistic_partial_write`,
  `pessimistic_write_or_fail`, `for_no_key_update` and `for_key_share`; `optimistic` and
  `dirty_read` fail, naming what to use.
- Not built: `db.createQueryBuilder().select("user").from(User.class, "user")`. `Db` has no
  table models, so it couldn't add the tenant and soft-delete filters; every repository has
  `createQueryBuilder` instead. Join conditions (`leftJoin(path, alias, condition)`) aren't built
  either: the condition goes in `where` for an inner join.
- Tests on Postgres in `tests/data` (`QueryBuilderTest`, and the tenant filter in `TenancyTest`);
  page "Query builder (TypeORM syntax)".

## Phase 3 as built (2026-12-28)
- The build checks of section 3, in `BuilderChecks`, which `QueryChecks` runs: every string a
  builder method takes is a constant (a literal, a `static final` string, or a sum of them), and
  reads as the runtime reads it. A chain written in one expression from `createQueryBuilder` is
  checked against the generated metamodel: aliases, properties and relations (with the closest
  name); each `:name` has a value in a `Map.of(...)` or `setParameter`, each value is used, and
  its type fits the property it's compared with (numbers compare across types); `:...names`
  takes a collection; what each terminal can return; the record `getMany(...)` reads into, with a
  component per selected value, or per `...AndSelect` join and the other way round; and updates
  and deletes have a `where`, set properties `update()` doesn't keep, and soft-delete only
  entities with `@DeletedAt`. A builder held in a variable has its strings checked per call.
- The build and the runtime share `QueryTokens`: the tokenizer, the walk over its tokens, and
  every message both give. marlin-processor can't depend on marlin-data, so it carries a copy;
  `QueryTokensCopyTest` fails when the copies differ in more than the package line.
- A column inside an aggregate, as in `count(user.id) > :n`, isn't what a value is compared with,
  so `:n` is bound as given and isn't type-checked against `user.id`.
- Moved to after launch (the user's decision, 2026-12-28): `marlin db sync` checking each chain
  against Postgres. It needs the plugin to write a chain's SQL at build time, which means the
  table and column names and most of `Select`'s rendering, then a pass through the CLI and
  `db/schema.json` as `@Query` has. Until then, a SQL function or operator a string misspells
  fails when the query runs.

