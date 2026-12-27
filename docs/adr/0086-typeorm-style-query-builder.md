# 0086. A query builder with TypeORM's syntax, checked at build time

**Status:** Proposed, before launch · **Date:** 2026-12-27 · **Builds on:** [0014](0014-compile-time-data-layer.md), [0085](0085-typed-query-builder.md)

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
For each call on a query builder, the processor reads the arguments and checks them against the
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
without the Tree API (Eclipse's, in some IDEs). The Gradle build, which uses javac, always checks.
The tenant and soft-delete filters are added to every table in the query, joined ones included.

### 5. Where it lives
In marlin-data, beside `select()`, rendering through ADR 0085's query model, so both builders
produce the same SQL, the same query budgets and the same Dev UI timeline. It costs nothing until
called: no metamodel is built for it at startup, since it reads the `TableModel`s that exist.

## Plan
Before launch, after ADR 0085 phase 1 (the query model):
1. **The builder and runtime checks:** the API in section 1, shapes in section 2, rendering, and
   the runtime checks; its tests run on Postgres in `tests/data`.
2. **Build-time checks:** the processor reads builder calls through the Tree API (its first use in
   the processor), with a failing-build test for each check in section 3, and `marlin db sync`
   checking whole chains.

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
- The processor gains a dependency on javac's Tree API. It's part of every JDK Marlin supports;
  under another compiler the checks move to runtime instead of failing.
