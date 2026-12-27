# 0070. Records from a field list: `marlin g entity Transaction id:uuid type:enum ...`

**Status:** Proposed, after launch · **Date:** 2026-12-25 · **Builds on:** [0014](0014-compile-time-data-layer.md), [0047](0047-mongodb-in-marlin-mongo.md), [0048](0048-one-database-of-each-kind.md), [0067](0067-builders-and-withers-for-records.md)

## Context
`marlin g entity Transaction` writes `record Transaction(UUID id) {}`, and `marlin g dto` an empty
record. The developer then types every component, its imports, and, for a table, the
annotations marlin-data reads (`@Table`, `@Id`, `@Version`, `@CreatedAt`, `@UpdatedAt`). For a
resource, the same fields are typed again in the create and update requests, their validation, and
the migration's columns.

Most of that is mechanical once the fields are known. Rails (`rails g model Transaction
amount:decimal`), Laravel and JHipster take a field list on the command line; NestJS's CLI doesn't,
and Spring has no generator at all. A field list fits Marlin well, because it already reads records
at build time: `marlin g migration` drafts SQL from `@Table` records, and `marlin g builder|with`
(ADR 0067) edits records in place.

## Decision

### One field syntax for every generator that writes a record
```bash
marlin g entity Transaction                                          # as today: the id only
marlin g entity Transaction amount:decimal type:enum createdAt:instant updatedAt:instant
marlin g entity Transaction amount:decimal type:enum --builder --with
marlin g entity 'Transaction(BigDecimal amount, TransactionType type, Instant createdAt)'
```

- **Two spellings, the same result.**
  - `name:type` pairs need no quotes in any shell.
  - A record header is how the record will read, but the shell needs it quoted: `(`, `)` and `,`
    are special in bash and zsh.

  Both spellings accept Java types as written (`BigDecimal`, `List<String>`, an app's own
  `OrderStatus`).
- **Short type names**, case-insensitive, so the common ones are quick to type:

  | Short name | Java type | Column (Postgres; the others in the data guide) |
  | --- | --- | --- |
  | `uuid` | `UUID` | `uuid` |
  | `string`, `text` | `String` | `varchar(255)`, `text` |
  | `string(80)` | `String` with `@Size(max = 80)` | `varchar(80)` |
  | `int`, `long`, `double` | primitive (`Integer` and so on with `?`) | `integer`, `bigint`, `double precision` |
  | `decimal`, `money` | `BigDecimal` | `numeric(19, 4)` |
  | `bool` | `boolean` | `boolean` |
  | `instant`, `date`, `time`, `duration` | `Instant`, `LocalDate`, `LocalTime`, `Duration` | `timestamptz`, `date`, `time`, `interval` |
  | `email`, `url` | `String` with `@Email` / `URI` | `varchar(320)`, `text` |
  | `json` | `@Json` component (a record or `Map`) | `jsonb` |
  | `bytes` | `byte[]` | `bytea` |
  | `list<T>`, `set<T>`, `map<K,V>` | `List<T>`, `Set<T>`, `Map<K,V>` | `jsonb`, or `text[]` for strings |
  | `enum`, `enum(OPEN,PAID)` | an enum named after the field (`type` gives `TransactionType`) | `varchar(32)` holding the constant's name (ADR 0014's stored enums) |

- **Modifiers after the type:**
  - `?` means optional: `note:text?` becomes a nullable column, and a boxed type for primitives.
  - `!` means required in requests: `@NotBlank` for strings, `@NotNull` otherwise.
  - `:unique` and `:index` add `@Unique` or `@Index` (ADR 0014).
  - `=value` sets a default: `@Default` in `@Config` records, a column default in migrations.
- **Field names** are written as given and become camelCase: `created_at` becomes `createdAt`.
  A Java keyword (`class`, `default`) or a repeated name fails with the name to use instead.
- **An unknown type** fails with the list of short names, unless it's a class the app already has,
  which is checked against `src/main/java`. A type the app doesn't have yet is allowed with
  `--allow-missing`, for writing several records in one go.

### `g entity` knows where the record is stored
The app's database decides the shape (ADR 0048: one relational database and MongoDB at most):

| The app has | `marlin g entity Transaction amount:decimal createdAt:instant` writes |
| --- | --- |
| No database | a plain record with the components, `UUID id` first unless a field is called `id` |
| Postgres, MySQL or Oracle (marlin-data) | `@Table("transactions")`, `@Id UUID id`, and the conventions below |
| MongoDB | `@Document("transactions")` with Mongo's `@Id` (ADR 0047) |
| Both | asks for `--store sql` or `--store mongo` |

Conventions, each skipped with `--plain`:
- `createdAt` and `updatedAt` of type `instant` get `@CreatedAt` and `@UpdatedAt`.
- `version:long` gets `@Version`, and `deletedAt:instant?` gets `@DeletedAt`.
- `tenantId` gets `@TenantId` when the app uses tenants.

Nothing else is added by name.

After writing, the CLI points to `marlin g migration create_transactions`, which already drafts
the table from the record. `--migration` writes the migration in the same step.

### Flags shared with ADR 0067 and the other generators
- `--builder` and `--with` add `@Builder` and `@With` (with `implements TransactionWith`). This is
  the same edit `marlin g builder|with` makes to an existing record.
- `--repo` also writes the entity's repository (`CrudRepository<Transaction, UUID>` for SQL,
  `DocumentRepository` for Mongo).
- `--dry-run`, `--force`, `--path`, `--flat` and `--project` work as they do for every generator.
- Enums are written next to the record, one file each, unless `--nested` puts them inside it.

### The same syntax around the entity
| Command | With fields it writes |
| --- | --- |
| `marlin g dto CreateTransaction amount:decimal! note:text?` | a request record with validation from the modifiers |
| `marlin g enum TransactionType DEPOSIT WITHDRAWAL` | the enum with its constants |
| `marlin g event TransactionPosted transactionId:uuid amount:decimal` | an `@Event` record for Kafka (ADR 0036) |
| `marlin g config payments gatewayUrl:url timeout:duration=10s retries:int=3` | a `@Config` record with `@Default`s (ADR 0039) |
| `marlin g res transaction amount:decimal! type:enum(DEPOSIT,WITHDRAWAL) note:text?` | the whole resource: the entity, create and update requests (required fields in create, all optional in update), the migration, the controller, the service, the tests filled in from the fields, and the TypeScript client after the next build |
| `marlin g field Transaction reference:string(40):unique` | one more component in an existing record. For a `@Table` record it also drafts `ALTER TABLE ... ADD COLUMN`, and names the requests that may want it, without changing them |
| `marlin remove field Transaction reference` | the component removed, and for a `@Table` record a draft `DROP COLUMN` migration, after showing who reads it |
| `marlin g entity --from-table transactions` | the record from `db/schema.json`, the snapshot `marlin db sync` writes, for a database that already exists |

### For agents
The MCP `generate` tool takes `fields` as a list of `{name, type, modifiers}`, so an agent sends
structure, not a string to quote. `marlin g ... --dry-run --json` returns the files it would write.

### Not doing
- Classes with setters or mutable entities: records only, as in ADR 0067.
- Guessing relations from names: `customerId:uuid` stays a UUID. Relations come in phase 4, with
  an explicit `ref(Customer)`.
- Rewriting records by hand-edited regex: edits go through the record parser ADR 0067 added to
  the CLI. It keeps comments, annotations and formatting it doesn't touch.
- Changing the processor or `marlin-metadata.json`: this is CLI only, and its output is ordinary
  source the processor already checks.

## Phases
1. The field syntax and short types; `g entity` with the database conventions, enums,
   `--builder`, `--with`, `--repo` and `--migration`; fields for `g dto`, `g enum`, `g event` and
   `g config`; MCP `fields`.
2. `g res` with fields: entity, requests with validation, migration, and tests that use them.
3. `g field` and `remove field`, with draft migrations; `g entity --from-table`.
4. Relations: `customer:ref(Customer)` writes `UUID customerId` plus the foreign key in the
   migration, and offers a result shape with `@Via` (ADR 0014); embedded records for Mongo.

## Consequences
- A record with its annotations, validation and migration is one command, typed once.
- The short type table becomes part of the CLI's contract. It's documented in the CLI guide, and
  `marlin g entity --types` prints it.
- Generated records stay ordinary source: deleting the flag or editing the file afterwards needs
  nothing from Marlin.
- `marlin g entity Transaction` without fields still writes what it writes today.
