# 0083. Money and Currency in `marlin-money`, and column rules on `@Column`

**Status:** Built · **Date:** 2026-12-27 · **Builds on:** [0014](0014-compile-time-data-layer.md), [0033](0033-typescript-client.md), [0047](0047-mongodb-in-marlin-mongo.md), [0048](0048-one-database-of-each-kind.md)

## Context
Fintech apps are a large share of what Marlin will be used for: payments, wallets, lending,
payroll, invoicing. Today an amount is a `BigDecimal`, and Marlin treats it as any number:

- **JSON and clients.** Jackson writes it as a JSON number, the OpenAPI document calls it
  `type: number` (`SpecBuilder`), and the TypeScript client types it `number` (`tsclient.rs`).
  In a browser, a JSON number is a double: `1234567890123.45` can arrive changed, silently.
- **Currency travels separately**, if at all, so nothing stops adding naira to dollars.
- **Rounding is whatever the code wrote.** `BigDecimal.multiply` and `divide` need a rounding
  choice at some point, and a missing one is a bug found in production or an
  `ArithmeticException`.
- **Splitting loses money.** Dividing a fee three ways and rounding each share loses or invents
  a minor unit; every team rewrites the allocation.
- **Precision is unchecked.** An entity's amount and its column's `numeric(p,s)` can disagree;
  the schema check (ADR 0014) sees `numeric` and nothing more.
- **`@Column` holds only a name.** Teams coming from JPA write
  `@Column(precision = 19, scale = 4, nullable = false, unique = true, ...)` and find that
  marlin-data takes none of it: a scale, a length, a comment or a read-only column can be said
  only in the migration, so nothing checks that the record and the column agree, and
  `marlin g migration` drafts a `BigDecimal` as a bare `numeric`.
- **Payment providers use minor units.** Paystack, Flutterwave and Stripe send and expect
  integers in kobo or cents; conversion code is written per app.

JSR 354 (Moneta) is Java's money standard, but it finds currency, rate and format providers at
runtime through `ServiceLoader`, which Marlin's wiring rule forbids, and it's large for what an
app needs.

## Decision

### 1. A module, `marlin-money`
`marlin add money` adds it. Core stays as it is; the module installs its JSON codecs, validators
and data mappings through the `Feature` SPI, and the processor recognises its types when the
module is on the class path.

### 2. `Currency`
```java
Currency ngn = Currency.of("NGN");   // code NGN, numeric 566, minor units 2
ngn.code(); ngn.numericCode(); ngn.scale();
```
- The ISO 4217 table is generated into the module at build time (a sorted array and a switch),
  so lookups read no file and use no reflection. Its source and date are in the module's README,
  and a release updates it.
- **Declared currencies** for what ISO doesn't cover, such as points, airtime units and
  stablecoins: `marlin.money.currencies.USDT.scale: 6` (and `name`). An unknown code fails with
  the codes that exist and how to declare one.
- It's `dev.blackmarlin.money.Currency`. `java.util.Currency` exists, but can't hold declared
  currencies; `currency.toJdk()` converts an ISO one when a library needs it.

### 3. `Money`
An immutable amount and currency, the amount always at the currency's scale.

```java
Money price = Money.of("1250.00", ngn);           // or Money.of("1250", "NGN")
Money fromProvider = Money.ofMinor(125_000, ngn);  // kobo
long kobo = price.minorUnits();                    // 125000
Money.zero(ngn);
```

- **One currency at a time.** `plus`, `minus`, `compareTo`, `min`, `max` and `isGreaterThan`
  take Money of the same currency, or throw `CurrencyMismatch` naming both currencies and saying
  to convert with an `ExchangeRate` first.
- **No silent rounding.** An operation that can produce more digits than the currency has needs
  a `RoundingMode`: `price.times(quantity)` for an integer, `price.times(rate, HALF_EVEN)` for a
  decimal, `price.dividedBy(4, HALF_EVEN)`. `Money.of("12.345", ngn)` throws: the amount has more
  decimals than NGN; pass a rounding mode or a currency with more.
- **Splits that never lose a minor unit.** `amount.split(3)` returns parts that differ by at most
  one minor unit and sum to the amount (100.00 → 33.34, 33.33, 33.33). `amount.allocate(70, 30)`
  and `allocate(List<BigDecimal>)` split by ratios, the remainder going to the largest parts
  first.
- **Percentages and basis points:** `amount.percent("1.5", HALF_EVEN)`, `amount.bps(25, HALF_UP)`.
- **Exchange rates are values, not a service.**
  ```java
  ExchangeRate rate = ExchangeRate.of(usd, ngn, "1545.20", Instant.now(), "CBN");
  Money naira = dollars.convert(rate, HALF_EVEN);
  ```
  Converting with a rate for other currencies throws. There's no global rate provider; an app
  that fetches rates writes a provider of its own. A later ADR can add one.
- **Formatting:** `price.format(Locale.of("en", "NG"))` gives `₦1,250.00`; `Money.parse(text,
  locale)` reads it back. `toString()` is `NGN 1250.00`, for logs.
- `equals` compares currency and amount at scale (`NGN 5.00` equals `NGN 5`); `hashCode` agrees.

### 4. JSON: the amount is a string
```json
{"amount": "1250.00", "currency": "NGN"}
```
- A string can't be turned into a double on the way, in any language. Reading accepts a string
  or a number; a number with more decimals than the currency is a 400 naming the field.
- `marlin.money.json: minor-units` switches the app to `{"amount": 125000, "currency": "NGN"}`
  for APIs that follow the payment providers. It's one setting for the whole app, so a client
  never sees both.
- A request body field can fix the currency with `@Currency("NGN")`; then a bare `"1250.00"` is
  accepted and a different currency is a 400.

### 5. Validation
- `@Positive` and `@PositiveOrZero` work on Money.
- `@MinMoney("0.01")` and `@MaxMoney("5000000.00")`, in the field's currency.
- `@Currencies({"NGN", "USD", "GHS"})` limits the currencies a field accepts.
- The 400 names the field and what was wrong, as validation does today.

### 6. OpenAPI and the TypeScript client
- OpenAPI gets a `Money` component: `amount` a string with a decimal pattern, `currency` a
  string (an enum when the field has `@Currencies` or `@Currency`). With `minor-units`, `amount`
  is an integer with `format: int64`.
- The TypeScript client gets `type Money = { amount: string; currency: string }`. It doesn't do
  arithmetic; the docs show using it with a decimal library on the client.
- Plain `BigDecimal` keeps writing numbers. `marlin.json.big-decimal-as-string: true` (off by
  default) makes it a string, with OpenAPI and the TS client following, for apps that want it
  everywhere.

### 7. Databases
- **Postgres, MySQL, Oracle (marlin-data).** A `Money total` component is two columns:
  `total_amount numeric(19,4)` and `total_currency char(3)` (`varchar(12)` once declared
  currencies are in play). `@Column(precision = 19, scale = 4)` changes the numeric (section 10). With
  `@Currency("NGN")` on the component it's one column, `total numeric(19,2)`, which most
  single-currency ledgers want.
- **The schema check** (ADR 0014) checks both: the build fails when the migration's
  `numeric(p,s)` can't hold the component (a smaller scale, or fewer integer digits), naming the
  column and the type to use. Drafted migrations (`marlin g migration`) write the right types.
- **MongoDB** stores `{amount: Decimal128, currency: "NGN"}`, or a bare `Decimal128` with
  `@Currency`. The generated validator requires both fields.
- **Repositories.** A derived query on a Money component compares within one currency
  (`findByTotalGreaterThan(Money)` filters on the currency too). `sumTotalByStatus` style finders
  return `Map<Currency, Money>`, or `Money` with `@Currency`.

### 8. A warning for floating-point money
The processor warns when a `double`, `float`, `Double` or `Float` component named `amount`,
`price`, `balance`, `fee`, `total`, `cost` or `salary` (or ending in one of them) is in an entity
or a request body: "use Money (marlin add money) or BigDecimal; a double can't hold 0.10
exactly." `@SuppressWarnings("marlin:money")` silences it. It's a warning, never an error.

### 9. Tests
`Money` and `Currency` need no app to test. `marlin-testing` adds nothing: `TestClient` sends and
reads Money as the app does, and `assertEquals(Money.of("33.34", ngn), parts.getFirst())` works.

### 10. `@Column` rules, checked against the migration
`@Column` in marlin-data gains JPA's attributes. They don't create anything: each is a rule the
build checks against `db/schema.json`, and what `marlin g migration` writes in a draft.

```java
@Table("accounts")
public record Account(
    @Id UUID id,
    @Column(precision = 19, scale = 4, comment = "Current available balance")
    BigDecimal accountBalance,
    @Column(name = "account_no", length = 20, unique = true) String accountNumber,
    @Column(insertable = false, updatable = false) Instant lastActivityAt) {
}
```

| Attribute | The build checks | A drafted migration writes |
| --- | --- | --- |
| `name` (or `value`, as today) | The column exists; setting both is an error | The column's name |
| `nullable` | `true`: the column allows null, like `@Nullable`. Default `false`, as today: `NOT NULL` | `not null` unless `true` |
| `unique` | A unique index on that one column, like `@Unique`; a duplicate answers 409 | `create unique index` |
| `length` (text) | A `varchar(n)` column has `n` ≥ `length`; `text` passes | `varchar(length)` |
| `precision`, `scale` (`BigDecimal`, `Money`) | `numeric(p,s)` holds them: the same scale, and at least as many integer digits | `numeric(precision, scale)` |
| `columnDefinition` | The column's type is the type the definition starts with, as Postgres prints it | The definition as written, such as `numeric(19,4) default 0` |
| `insertable = false` | A `NOT NULL` column has a default, since inserts leave it out | — |
| `updatable = false` | — | — |
| `comment` | A warning when the column's comment differs | `comment on column ... is '...'` |

- `insertable = false` leaves the column out of the generated `INSERT`, and `updatable = false`
  out of `UPDATE`; with both it's read-only, filled by a default or a trigger, and it may map a
  `generated always as` column, which the schema check rejects today.
- `nullable` keeps Marlin's default, `NOT NULL`, which differs from JPA's `true`. A JPA habit
  of writing `nullable = false` everywhere is harmless; leaving it out doesn't make a column
  nullable.
- `length` on a record that's also a request body doesn't validate requests: `@Size(max = ...)`
  does, as today, so the 400 and the column's limit can differ on purpose.
- Every mismatch names the column, what the record says and what the migration has, and to
  change one or the other: "accounts.account_balance is numeric(12,2), but
  Account.accountBalance has @Column(precision = 19, scale = 4). Change the column in a new
  migration (`marlin g migration` drafts it), or change the attribute."
- An attribute on a component of the wrong type, such as `scale` on a `String`, fails the build
  with the types it applies to.
- MySQL and Oracle (ADR 0048) get the same rules with their own type names when their schema
  snapshots arrive. MongoDB has no columns; `@Column` there is a build error naming `@Field`.

## Plan
In three phases, each with its own commits and tests:
1. **The types and the wire:** `Currency` with the generated ISO table and declared currencies;
   `Money` with arithmetic, splits, rates and formatting; JSON in both modes; validation;
   OpenAPI and the TypeScript client; `marlin add money`; the Money page in the docs.
2. **`@Column` rules (section 10)** for every column, not only Money: the attributes, their
   checks against `db/schema.json` (which `marlin db sync` extends with lengths, precision,
   scale, defaults and comments), drafted migrations, and insert and update lists in the
   generated repositories. It doesn't need phase 1 or storage, so it comes before storage.
3. **Storage:** marlin-data Money columns, the schema check and drafted migrations, MongoDB,
   repository comparisons and sums; the floating-point warning, with a failing-build test for
   each processor check.

`marlin-metadata.json` gains Money components and their currency rules; `cli/src/metadata.rs`
and the OpenAPI builder change with it.

## Not doing
- JSR 354 as the base (Context). An adapter (`toMonetary()`, `fromMonetary()`) can come later
  if apps ask.
- `Money<NGN>` with the currency as a type parameter: it catches mixing at compile time, but it's
  awkward in records, JSON and generics, and most apps know the currency only at runtime.
- A built-in exchange rate provider or a rates cache.
- Arithmetic in the TypeScript client.
- Changing what plain `BigDecimal` writes by default; that would break existing clients.
- **Creating or changing tables from `@Column` when the app starts** (Hibernate's `ddl-auto`).
  Migrations stay the schema's only author (ADR 0014); `@Column` states what the record expects,
  the build checks it, and `marlin g migration` drafts the SQL for you to read and commit.
- **`@Column(table = ...)`**, JPA's secondary tables: a record maps one table. Data from another
  table is a [relation](0014-compile-time-data-layer.md) result shape or a `@Query`.

## Consequences
- An amount's currency, scale and rounding are part of its type, so the common money bugs stop
  compiling or fail loudly at the first test.
- JSON money can't be corrupted by a client's floats, and clients see one documented shape.
- Columns that can't hold the amounts fail the build, before a deploy truncates a value.
- `marlin-money` is one more module to keep current, including the ISO 4217 table.
- The ledger (ADR 0084) builds on it.
- A record says what its columns must be, in the attributes JPA users know, and the build holds
  the migration to it; JPA's default `nullable = true` is not Marlin's, which the docs say
  where `@Column` is introduced.

## Phase 1 as built (2026-12-28)
`framework/marlin-money`, `marlin add money` and the
[Money and currency](../../docs-site/docs/techniques/money.md) page. Differences from the decision
above:

- **`@InCurrency("NGN")`, not `@Currency("NGN")`**: an annotation can't share the name of the
  `Currency` class in the same package, and an app that uses both would have to qualify one.
- **The ISO table is generated by a tool and checked in** (`tools/IsoTable.java`), not at build
  time: it's the 154 currencies a country uses, from the JDK 25 copy of the ISO table, and a
  checked-in file reads as a table and doesn't change with the JDK a build runs on. The README
  says how to regenerate it.
- **`Money` is a record**, `Money(BigDecimal amount, Currency currency)`, so it pattern-matches;
  its constructor puts the amount at the currency's scale and throws for more decimals.
  `Money.sum(currency, amounts)` and `ExchangeRate.inverse(decimals, rounding)` are added.
- **JSON errors** are 400s naming the field, such as `amount: 12.345 has 3 decimals, but NGN has
  2`. The mode is read once as the app starts; in one JVM, the app started last decides it.
- **Validation messages** name the currency: `must be at least NGN 100.00`,
  `must be in NGN or USD; got GHS`. `@Min` and `@Max` on Money fail the build, naming
  `@MinMoney` and `@MaxMoney`; each check has a failing-build test.
- **OpenAPI**: a field with `@Currencies` or `@InCurrency` is `allOf` the `Money` component and
  a `currency` enum; the processor passes the codes in the field's `constraints` as
  `x-marlin-currencies`. AsyncAPI gets the same component for events that hold Money.
- **The TypeScript client** writes `export interface Money`, with `amount: number` when
  application.yml sets `minor-units`. A client generated from a running app's contract
  (`--from`) assumes strings. The client's own checks skip Money; the server checks it.
- **Not yet built:** `marlin.json.big-decimal-as-string` for plain `BigDecimal` moves to phase 3,
  with storage. `marlin g`'s `money` short type stays `BigDecimal` until Money can be stored.

## Phase 2 as built (2026-12-28)
The `@Column` rules of section 10, for every `@Table` record. The plan's phases 2 and 3 swapped
places, since these rules don't need storage. Differences from the decision above:

- **`marlin db sync` records sizes and comments**: a column's `type` is `format_type` with its
  modifier (`character varying(80)`, `numeric(19,4)`), and each column has a `comment`. A
  snapshot written before has no `comment` key; the build then skips `length`, `precision`,
  `scale`, `columnDefinition` and `comment` with one warning to sync again. `nullable`,
  `unique` and `insertable` are checked against any snapshot.
- **`length` checks `character varying` and `character` only**; `text` passes, as do longer
  columns. **`precision` and `scale`** pass a plain `numeric`, and a `numeric(p,s)` with the
  same scale and at least as many integer digits.
- **`columnDefinition`** is compared by the type it starts with, up to the first `default`,
  `not`, `null`, `check`, `references`, `unique`, `primary`, `generated`, `collate` or
  `constraint`, with Postgres's aliases spelled out (`varchar`, `int`, `timestamptz`,
  `decimal` and so on). A draft writes the definition as given.
- **`unique = true`** declares the same index `@Unique` would, named `{table}_{column}_key`,
  so the build, the draft and the 409 for a duplicate are `@Unique`'s. With both on one
  component, one index counts.
- **`insertable = false`** on a `NOT NULL` column with no default, identity or generation fails
  the build; a draft writes a commented `set default` for you to finish. With both `false`, a
  component may map a generated column.
- **Attributes that can't fit the component** fail the build, each with a test: `length` off a
  `String`, `precision` or `scale` off a `BigDecimal` (Money joins in phase 3), `scale` without
  `precision`, a precision outside 1 to 1000, `length` below 1, `nullable = true` on a
  primitive, and `value` with `name`.
- **MongoDB**: `@Column` on a document component fails the build, naming `@Field`.
- **`marlin g entity --from-table`** reads `character varying(n)` as `string(n)`.
- **Not built:** `updatable = false` has no schema check, as planned. A `columnDefinition`'s
  default, constraints and collation aren't compared; only its type is.

## Phase 3 as built (2026-12-28)
Storage, in a smaller form than section 7, chosen so nothing built now has to be rewritten when
the rest arrives:

- **`@InCurrency("NGN") Money` is one `numeric` column**, as section 7 decides, read and written
  through `MoneyColumns` in marlin-money, so marlin-data doesn't depend on marlin-money. A draft
  writes `numeric(19, s)` with the ISO currency's decimals; the schema check fails a `numeric(p,s)`
  with fewer decimals than the currency, and `@Column(scale = ...)` below them.
- **A `Currency` component is a text column** holding the code (`varchar(12)` in drafts and field
  lists).
- **Money without `@InCurrency` in a table fails the build**, naming two fixes: `@InCurrency`, or
  `BigDecimal totalAmount` and `Currency totalCurrency`. Those two components use the columns
  `total_amount` and `total_currency`, the ones section 7's two-column Money will use, so moving
  to it later needs no migration.
- **Finders and `@Query`** take Money in the component's currency and throw `CurrencyMismatch`
  for another; a `@Query` Money parameter needs `@InCurrency` or `.amount()`.
- **MongoDB** stores an `@InCurrency` amount as a bare `Decimal128` and other Money as
  `{amount, currency}`, which the validator requires. Greater and less than on Money without
  `@InCurrency` fail the build.
- **The floating-point warning** (section 8) covers `@Table` and `@Document` records and request
  bodies, once per record.
- **`marlin.json.big-decimal-as-string`** writes every plain `BigDecimal` as a string; OpenAPI
  says `string` with `format: decimal`, and the TypeScript client `string`. Reading accepts both.
- **Field lists**: `money(NGN)` is `@InCurrency("NGN") Money`; a bare `money` is `Money` in
  requests, events and documents, and an error in a table; `currency` is `Currency`. They need
  marlin-money in the build, and say to run `marlin add money` when it's missing.
- **After launch:** a Money component as two columns without `@InCurrency`, and finders that sum
  Money (`Map<Currency, Money>`). Both add to what's here; neither changes it.
