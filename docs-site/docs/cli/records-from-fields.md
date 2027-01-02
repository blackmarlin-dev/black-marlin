---
title: Generating records from fields
---

# Generating records from fields

`marlin g entity`, `dto`, `event`, `config` and `res` take a list of fields, the way
`rails g model` does. One command writes the record with its imports and annotations, the
enums it needs, and for a table, the migration and the repository:

```sh
marlin g entity transaction amount:decimal 'type:enum(DEPOSIT,WITHDRAWAL)' \
  'note:text?' createdAt:instant version:long --migration --repo
```

Use it when you know the fields. Without fields, every generator writes what it always has,
such as `record Transaction(UUID id)`. The output is ordinary source: edit it afterwards like
anything you wrote.

## Quick start

In an app with Postgres (`marlin add postgres`), the command above writes four files:

```java
@Table("transactions")
public record Transaction(
    @Id UUID id,
    BigDecimal amount,
    TransactionType type,
    String note,
    @CreatedAt Instant createdAt,
    @Version long version) {
}
```

```sql
create table transactions (
    id          uuid primary key,
    amount      numeric(19, 4) not null,
    type        varchar(32) not null,
    note        text,
    created_at  timestamp with time zone not null default now(),
    version     bigint not null default 0
);
```

The other two are `enums/TransactionType.java` and `repository/TransactionsRepository.java`.
The repository is registered in the nearest module, with the module that provides the database.

A whole resource takes the same fields:

```sh
marlin g res transaction amount:decimal 'type:enum(DEPOSIT,WITHDRAWAL)' 'note:text?'
```

The create request requires every field without `?`, since its column is `not null`. The update
request makes every field optional, and the service keeps the current value of each one a request
leaves out. The controller test sends values made up from the field types, and checks that a
create without the first required field answers 400.

## Field syntax

A field is `name:type`, then modifiers. The name becomes camelCase, so `created_at` is
`createdAt`. Short type names are case-insensitive; Java types are written as they are:
`BigDecimal`, `List<String>`, or a class the app has, such as `OrderStatus`.

| Type | Java | Postgres column |
| --- | --- | --- |
| `uuid` | `UUID` | `uuid` |
| `string`, `string(80)` | `String`, with `@Size(max = 80)` in requests | `varchar(255)`, `varchar(80)` |
| `text` | `String` | `text` |
| `int`, `long`, `double` | `int`, `long`, `double`; `Integer` and so on with `?` | `integer`, `bigint`, `double precision` |
| `decimal` | `BigDecimal` | `numeric(19, 4)` |
| `money(NGN)` | `@InCurrency("NGN") Money` ([marlin-money](../techniques/money.md#storing-money)) | `numeric(19, 2)`, the currency's decimals |
| `money` | `Money`, in requests, events and documents; a table needs a currency | — |
| `currency` | `Currency` | `varchar(12)` |
| `bool` | `boolean` | `boolean` |
| `instant`, `date`, `time` | `Instant`, `LocalDate`, `LocalTime` | `timestamp with time zone`, `date`, `time` |
| `duration` | `Duration`; not in tables or documents | — |
| `email` | `String`, with `@Email` in requests | `varchar(320)` |
| `url` | `URI`; `String` in tables and documents | `text` |
| `json` | `@Json Map<String, Object>` in tables | `jsonb` |
| `bytes` | `byte[]` | `bytea` |
| `list<T>` | `List<T>` | `text[]`, `uuid[]`, `integer[]`, `bigint[]`; else `@Json`, `jsonb` |
| `set<T>`, `map<K,V>` | `Set<T>`, `Map<K, V>`, `@Json` in tables | `jsonb` |
| `enum`, `enum(A,B)` | an enum named after the record and field: `TransactionType` | `varchar(32)` |
| `ref(Customer)` | `UUID customerId`, the related entity's id type | `customer_id uuid references customers (id)` |

`marlin g entity --types` prints the table.

| Modifier | Meaning |
| --- | --- |
| `?` or `:optional` | a nullable column; a boxed primitive; `Optional<T>` in a `@Config` record |
| `!` or `:required` | required in requests: `@NotBlank` for strings, `@NotNull` otherwise |
| `:unique`, `:index` | `@Unique` or `@Index`, and the index in the migration |
| `=value` | `@Default("value")` in a `@Config` record; a column default in migrations |

Modifiers go in any order: `email:email:unique!`. Put `!` last, since `!` followed by other
characters is history expansion in bash and zsh.

**Quote fields with `?`, `()` or `<>`.** Shells read them as patterns and redirects:
`'note:text?'`, `'type:enum(A,B)'`, `'tags:list<string>'`. Plain pairs and the word modifiers,
such as `note:text:optional`, need no quotes.

A record header works too, in quotes. Its types are Java types or short names, and pairs can
follow it:

```sh
marlin g entity 'Transaction(BigDecimal amount, Instant createdAt)' 'note:text?'
```

## Where the record is stored

`marlin g entity` writes for the app's database:

| The app has | The record |
| --- | --- |
| no database | a plain record, with `UUID id` first unless a field is called `id` |
| Postgres (`marlin-data`) | `@Table("transactions")`, `@Id UUID id`, and the conventions below |
| MongoDB (`marlin-mongo`) | `@Document("transactions")` with Mongo's `@Id` |
| both | add `--store sql` or `--store mongo` |

Hexagonal apps keep the domain record free of `@Table`, as `marlin g res` does; `--store sql`
asks for one anyway.

A few names get annotations, which `--plain` skips:

- `createdAt` and `updatedAt` instants get `@CreatedAt` and `@UpdatedAt`;
- `version:long` gets `@Version`;
- `'deletedAt:instant?'` gets `@DeletedAt`;
- `tenantId` gets `@TenantId` when the app uses tenants.

Nothing else is added by name; `customerId:uuid` stays a UUID.

## References

`customer:ref(Customer)` points at another entity. In a table, it's the key: a `customerId`
component of the customer's id type, and a foreign key in the migration. The command prints the
result shape that reads the related row (see [relations](../data/relations.md)):

```java
record OrderWithCustomer(Order order, @Via("customer_id") Customer customer) {}
```

In MongoDB it's `@Ref(Customer.class) Customer customer`, which stores the customer's id and
loads the customer with the order. A field typed as one of the app's records, such as
`shipping:Address`, is stored as an embedded document.

## Other generators

| Command | Writes |
| --- | --- |
| `marlin g dto create-transaction amount:decimal! 'note:string(500)?'` | a request record, validated from the modifiers |
| `marlin g enum transaction-type deposit withdrawal` | `enum TransactionType { DEPOSIT, WITHDRAWAL }` |
| `marlin g event transaction-posted transactionId:uuid amount:decimal` | an `@Event` record, keyed by `transactionId` |
| `marlin g config payments gatewayUrl:url timeout:duration=10s` | `@Config("payments")` with `@Default("10s")` ([config](../overview/configuration.md)) |

An event's `@Key` is the field called `id`, else the first one named like `orderId`, else the
first field.

## Flags

| Flag | For | Does |
| --- | --- | --- |
| `--migration` | `g entity` on SQL | writes `V<n>__create_<table>.sql` from the fields |
| `--repo` | `g entity` | writes `<Plural>Repository` and registers it |
| `--builder`, `--with` | entity, dto, event | `@Builder`; `@With` with `implements <Record>With` ([builders and withers](../fundamentals/builders-and-withers.md)) |
| `--nested` | entity, dto, event | puts the enums inside the record: `Transaction.Type` |
| `--store sql`, `--store mongo` | `g entity` | picks the database when the app has both |
| `--plain` | `g entity` | no annotations from field names |
| `--allow-missing` | any | allows types the app doesn't have yet, to write several records in a row |
| `--from-table <table>` | `g entity` | reads the record from `db/schema.json` |

`--dry-run`, `--force`, `-p` and `--flat` work as they do for [every generator](overview.md#generate).

## Changing a record

`marlin g field` adds components to a record that exists. Only the component list and imports
change; comments and formatting elsewhere stay:

```sh
marlin g field Transaction 'reference:string(40):unique'
```

For a `@Table` record it drafts the migration. A `not null` column without a default is added
nullable first, so you can fill the rows already in the table:

```sql
alter table transactions add column reference varchar(40);
-- Fill reference on the rows already in transactions, such as:
-- update transactions set reference = ... where reference is null;
alter table transactions alter column reference set not null;
alter table transactions add constraint transactions_reference_key unique (reference);
```

It also lists the code that calls `new Transaction(...)`, which needs the new value, and names
`CreateTransactionRequest` and `UpdateTransactionRequest` when they exist, without changing them.

`marlin remove field Transaction reference` takes the component off, with the imports only it
used, and drafts `alter table transactions drop column reference`. Code that reads the field or
creates the record is listed first, and nothing changes without `--force`.

For a table that exists already, `marlin g entity --from-table transactions` writes the record
from `db/schema.json`, the snapshot [`marlin db sync`](../data/schema-checks.md) writes. A column
whose name isn't the field's in snake_case gets `@Column`, and a `character varying(80)` column
becomes `string(80)`. A `version` integer column with `default 0` gets `@Version`, and a
`tenant_id` column gets `@TenantId`; if the app has no `Tenants` yet, the build names the
provider to add. A `version` without a default is a number the app sets, and stays plain.

## Testing

The build checks what the generators write, like any other code. Run `marlin db sync` after a
generated migration, so the build compares each `@Table` record with its table. `marlin g res`
writes the controller test; `./gradlew test` runs it against Postgres in Docker.

## Coming from Rails, Spring Boot or NestJS

| You know | In Black Marlin |
| --- | --- |
| `rails g model Transaction amount:decimal` | `marlin g entity transaction amount:decimal --migration` |
| `rails g scaffold` | `marlin g res transaction amount:decimal` |
| `rails g migration AddReferenceToTransactions` | `marlin g field Transaction reference:string` |
| JHipster's entity generator | `marlin g res` with fields |
| `nest g resource` (no fields) | `marlin g res`, with fields |
| Spring Boot | no generator; the record, migration and repository are written by hand |

## When it fails

**A type with a typo:**

```text
error: amount: `decmal` isn't a short type, a Java type or a class in this
  app. Did you mean decimal? Short types: uuid, string, text, int, long,
  double, decimal, money, currency, bool, instant, date, time, duration,
  email, url, json, bytes, list, set, map, enum, ref. `marlin g entity
  --types` lists them; --allow-missing writes a class the app doesn't have
  yet.
```

**A name that's a reserved word in SQL**, which a column can't be:

```text
error: limit: `limit` is a reserved word in SQL, so it can't be a column. Name
  the field orderLimit instead
```

**A Java keyword:**

```text
error: `class` is a Java keyword, so it can't be a field name: use kind
  instead
```

**A type the store can't hold:**

```text
error: timeout: marlin-data has no column for Duration. Store a number, such
  as timeoutSeconds:long, or text it parses
```

**A reference to an entity the app doesn't have:**

```text
error: payer: ref(Customer) points at an entity this app doesn't have. Write
  it first (`marlin g entity Customer ...`), or pass --allow-missing for one
  you're about to write
```

**Removing a field that code still reads:**

```text
error: nothing was removed. This code reads note or creates Transaction, and
  needs changing with it:
src/main/java/com/example/shop/transaction/service/TransactionsService.java:35
  reads note
src/main/java/com/example/shop/transaction/service/TransactionsService.java:31
  creates Transaction
Change it first, or pass --force to remove note anyway and fix what the build
  then reports.
```

**An unquoted `?`, `()` or `<>`** fails in the shell before `marlin` runs. Quote the field:

```text
zsh: no matches found: note:text?
```

## Related pages

- [The marlin CLI](overview.md): every generator
- [Entities](../data/entities.md): the annotations a `@Table` record takes
- [Migrations](../data/migrations.md) and [schema checks](../data/schema-checks.md)
- [Relations](../data/relations.md): result shapes with `@Via`
- [Builders and withers](../fundamentals/builders-and-withers.md)
