---
title: Money and currency
---

# Money and currency

marlin-money gives amounts a type: `Money` is an amount and its `Currency`, always at the
currency's number of decimals. Amounts of two currencies don't mix, nothing rounds without
being told how, and JSON sends the amount as a string so no client turns it into a double. Use
it for prices, balances, fees, payouts and anything else a person would call money.

## Quick start

```bash
marlin add money
```

```text
Updated build.gradle.kts
Updated src/main/resources/application.yml
```

A service that works out a fee:

```java
package com.example.pay.payments.service;

import dev.blackmarlin.money.Money;
import java.math.RoundingMode;

public class FeesService {

    private static final Money CAP = Money.of("2000.00", "NGN");

    /** 1.5% of the amount, at most NGN 2,000. */
    public Money fee(Money amount) {
        return amount.percent("1.5", RoundingMode.HALF_EVEN).min(CAP);
    }
}
```

A controller that takes Money in its body and returns it:

```java
@Public
@Controller("/payments")
public class PaymentsController {

    public record Charge(
        @NotNull @InCurrency("NGN") @MinMoney("100.00") @MaxMoney("5000000.00")
        Money amount,
        int payers) {
    }

    public record Quote(Money amount, Money fee, Money total, List<Money> shares) {
    }

    private final FeesService fees;

    public PaymentsController(FeesService fees) {
        this.fees = fees;
    }

    @Post("/quote")
    public Quote quote(@Body Charge charge) {
        Money fee = fees.fee(charge.amount());
        Money total = charge.amount().plus(fee);
        return new Quote(charge.amount(), fee, total,
            total.split(Math.max(charge.payers(), 1)));
    }
}
```

`@InCurrency("NGN")` lets a client send the bare amount:

```bash
curl -X POST localhost:6275/payments/quote \
  -H 'content-type: application/json' -d '{"amount":"10000.00","payers":3}'
```

```json
{"amount":{"amount":"10000.00","currency":"NGN"},
 "fee":{"amount":"150.00","currency":"NGN"},
 "total":{"amount":"10150.00","currency":"NGN"},
 "shares":[{"amount":"3383.34","currency":"NGN"},
           {"amount":"3383.33","currency":"NGN"},
           {"amount":"3383.33","currency":"NGN"}]}
```

The three shares add up to the total exactly; the kobo left over goes to the first.

## Currency

```java
Currency ngn = Currency.of("NGN");
ngn.code();         // "NGN"
ngn.numericCode();  // 566
ngn.scale();        // 2: amounts have two decimals (kobo)
Currency.of("JPY").scale();   // 0
Currency.of("KWD").scale();   // 3
```

The ISO 4217 table of currencies countries use is compiled into the module, so a lookup reads
no file. `Currency.of` accepts lower case and throws for a code it doesn't know.

For units ISO doesn't have, such as loyalty points, airtime or a stablecoin, declare them in
config:

```yaml
marlin:
  money:
    currencies:
      USDT: { scale: 6, name: Tether USD }
      POINTS: { scale: 0 }
```

It's `dev.blackmarlin.money.Currency`, not `java.util.Currency`, which can't hold declared
currencies. `ngn.toJdk()` converts an ISO one for a library that needs it.

## Money

```java
Money price = Money.of("1250.00", ngn);           // or Money.of("1250", "NGN")
Money fromProvider = Money.ofMinor(125_000, ngn);  // kobo, as Paystack sends it
long kobo = price.minorUnits();                    // 125000
Money none = Money.zero(ngn);
```

An amount is always at its currency's scale: `Money.of("1250", "NGN")` is `NGN 1250.00`, and
`NGN 5` equals `NGN 5.00`. `toString()` gives `NGN 1250.00`, for logs.

### Arithmetic in one currency

`plus`, `minus`, `compareTo`, `min`, `max`, `isGreaterThan` and `isLessThan` take Money of the
same currency. Anything else throws `CurrencyMismatch`; convert with an exchange rate first.

```java
Money total = price.times(3).plus(Money.of("500", ngn));   // NGN 4250.00
boolean big = total.isGreaterThan(Money.of("1000", ngn));
Money sum = Money.sum(ngn, List.of(price, total));
```

### Rounding is always said

An operation that can make more decimals than the currency has takes a `RoundingMode`, and an
amount with too many decimals throws instead of rounding quietly.

```java
price.times(3);                                  // whole numbers need none
price.times(new BigDecimal("1.075"), HALF_EVEN);
price.dividedBy(4, HALF_EVEN);
price.percent("1.5", HALF_EVEN);                 // 1.5%
price.bps(25, HALF_UP);                          // 25 basis points, 0.25%
Money.of(new BigDecimal("12.345"), ngn, HALF_EVEN);   // NGN 12.34
```

### Splits that never lose a minor unit

```java
Money.of("100", ngn).split(3);         // 33.34, 33.33, 33.33
Money.of("100", ngn).allocate(70, 30); // 70.00, 30.00
Money.of("0.05", ngn).allocate(2, 1, 1); // 0.03, 0.01, 0.01
```

The parts always add up to the amount. A remainder of minor units goes one each to the largest
ratios first.

### Exchange rates

A rate is a value, not a service: fetch rates where your app gets them.

```java
ExchangeRate rate = ExchangeRate.of(usd, ngn, "1545.20", Instant.now(), "CBN");
Money naira = Money.of("10", usd).convert(rate, HALF_EVEN);   // NGN 15452.00
ExchangeRate back = rate.inverse(10, HALF_EVEN);
```

Converting Money in a currency the rate doesn't start from throws `CurrencyMismatch`.

### Formatting

```java
Locale nigeria = Locale.of("en", "NG");
Money.of("1250", ngn).format(nigeria);        // ₦1,250.00
Money.parse("₦1,250.00", nigeria);            // NGN 1250.00
Money.of("12.5", usd).format(Locale.US);      // $12.50
```

## JSON

Money is an object with the amount as a string:

```json
{"amount": "1250.00", "currency": "NGN"}
```

A string can't become a double on its way through a browser. Reading also accepts a number, as
long as it has no more decimals than the currency. A `Currency` on its own is its code,
`"NGN"`.

Payment providers send whole minor units. To use them in your own API too, switch the whole
app:

```yaml
marlin:
  money:
    json: minor-units    # {"amount": 125000, "currency": "NGN"}
```

It's one setting for the app, so a client never sees both shapes.

Plain `BigDecimal` fields stay JSON numbers. To write them as strings too, everywhere in the
app, set `marlin.json.big-decimal-as-string: true`; OpenAPI and the TypeScript client then
say `string`, and reading accepts both.

## Validation

| Annotation | Checks |
| --- | --- |
| `@Positive`, `@PositiveOrZero` | The amount is more than 0, or at least 0 |
| `@MinMoney("0.01")`, `@MaxMoney("5000000.00")` | The amount, in the field's own currency |
| `@Currencies({"NGN", "USD"})` | The currencies the field accepts |
| `@InCurrency("NGN")` | The one currency the field takes; a bare `"1250.00"` is accepted too |

They go on Money components of a request body, next to the usual
[validation](../overview/validation-and-binding.md) annotations. A failing request gets a `400`
naming the field:

```json
{"type":"about:blank","title":"Bad Request","status":400,
 "detail":"amount must be at least NGN 100.00",
 "errors":[{"field":"amount","message":"must be at least NGN 100.00"}]}
```

## OpenAPI and the TypeScript client

OpenAPI gets a `Money` component, its `amount` a string with a decimal pattern (an `int64`
integer with `minor-units`). A field with `@Currencies` or `@InCurrency` lists the currencies
it takes.

The [TypeScript client](../apis/typescript-client.md) gets the same shape:

```ts
export interface Money {
  /** A decimal such as "1250.00"; do arithmetic with a decimal library. */
  amount: string;
  /** An ISO 4217 code, such as "NGN", or one the app declares. */
  currency: string;
}
```

The client doesn't do arithmetic. In the browser, use a decimal library such as decimal.js or
dinero.js on the string.

## Storing money

A Money component in a `@Table` record names its currency with `@InCurrency`, and is one
`numeric` column holding the amount. A `Currency` component is a text column holding the code:

```java
@Table("invoices")
public record Invoice(
    @Id UUID id,
    @InCurrency("NGN") Money total,      // total numeric(19, 2)
    BigDecimal feeAmount,                // fee_amount numeric(19, 4)
    Currency feeCurrency) {              // fee_currency varchar(12)
}
```

- **Amounts in several currencies** go in two components, an amount and its `Currency`, named
  `feeAmount` and `feeCurrency` as above. Build the Money where you need it:
  `Money.of(invoice.feeAmount(), invoice.feeCurrency())`.
- **Finders and queries** take Money: `findByTotalGreaterThan(Money min)` compares amounts, and
  throws `CurrencyMismatch` for an amount in another currency. A `@Query` parameter needs
  `@InCurrency("NGN")` too, or pass `min.amount()`.
- **The column must keep the currency's decimals.** With
  [`db/schema.json`](../data/schema-checks.md), `numeric(12,0)` for NGN fails the build, and
  `marlin g migration` writes `numeric(19, 2)`, or the type `@Column(precision = ..., scale =
  ...)` gives.
- **MongoDB** stores an `@InCurrency` amount as a `Decimal128`, and any other Money as
  `{amount: Decimal128, currency: "NGN"}`, which the collection's validator requires. Greater
  and less than work on amounts in one currency only.
- **Field lists**: `marlin g res invoices total:money\(NGN\) feeAmount:decimal
  feeCurrency:currency` writes the record above, its migration and a test. A bare `money` works
  in requests and documents.

A `double` or `float` component named like money (`amount`, `price`, `balance`, `fee`, `total`,
`cost`, `salary`, or ending in one of them) in an entity or a request body gets a warning:

```text
Invoice.java:23: warning: Invoice.shippingFee is a double, which can't hold
  amounts such as 0.10 exactly, so sums drift. Use Money (marlin add money) or
  BigDecimal. If it isn't money, @SuppressWarnings("marlin:money") hides this.
```

## Configuration

| Key | Default | Meaning |
| --- | --- | --- |
| `marlin.money.json` | `decimal-string` | `decimal-string` or `minor-units`, for every Money in JSON |
| `marlin.money.currencies.<CODE>.scale` | — | Declares a currency with that many decimals |
| `marlin.money.currencies.<CODE>.name` | the code | Its name for people |
| `marlin.json.big-decimal-as-string` | `false` | `true` writes every plain `BigDecimal` as a string |

## Testing

Money needs no app to test: build values and compare them.

```java
@Test
void aQuoteSplitsTheTotalWithoutLosingAKobo(TestClient client) {
    TestResponse response = client.post("/payments/quote",
        Map.of("amount", "10000.00", "payers", 3));
    assertEquals(200, response.status(), response.body());
    Quote quote = response.json(Quote.class);
    assertEquals(Money.of("150.00", "NGN"), quote.fee());
    assertEquals(List.of(Money.of("3383.34", "NGN"), Money.of("3383.33", "NGN"),
        Money.of("3383.33", "NGN")), quote.shares());
}
```

`TestClient` sends and reads Money as the app does. In a test that runs without the app,
`Currency.declare("USDT", 6, "Tether USD")` declares a currency.

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| JSR 354 `MonetaryAmount` (Moneta) | dinero.js, or a `number` | `Money` |
| `Monetary.getCurrency("NGN")` | A currency string | `Currency.of("NGN")` |
| jackson-datatype-money | A custom transformer | Built in: `{"amount": "1250.00", "currency": "NGN"}` |
| `@DecimalMin` on a `BigDecimal` | `@Min` from class-validator | `@MinMoney("0.01")` |
| A rate provider found at runtime | A rates API | `ExchangeRate`, a value you build |

Moneta finds its currency and rate providers at runtime with `ServiceLoader`. marlin-money
compiles the ISO table in and takes rates as values, so nothing is looked up as the app runs.

## When it fails

**A currency nobody declared**, in a request body:

```text
Invalid request body: amount: currency "XYZ" isn't an ISO 4217 currency or one
  this app declares. Use a code such as NGN, USD or EUR, or declare it in
  config: marlin.money.currencies.XYZ.scale: 2
```

**More decimals than the currency has**:

```text
Invalid request body: amount: 12.345 has 3 decimals, but NGN has 2
```

**Another currency on an `@InCurrency` field**:

```text
Invalid request body: amount: currency must be NGN, the currency this field
  takes; got USD
```

**An amount with too many decimals in code**, `Money.of("12.345", ngn)`:

```text
NGN 12.345 has more decimals than NGN's 2. Pass a rounding mode,
  Money.of(amount, currency, RoundingMode.HALF_EVEN), or use a currency with
  more decimals.
```

**Adding two currencies** throws `CurrencyMismatch`:

```text
Can't add USD 5.00 to NGN 1250.00: they're different currencies. Convert one
  first with an ExchangeRate: amount.convert(rate, RoundingMode.HALF_EVEN).
```

**A number check on Money** fails the build:

```text
PaymentsController.java:22: error: @Min goes on a number, but Charge.amount is
  dev.blackmarlin.money.Money. For an amount use @MinMoney("0.01").
```

**Money in a table without a currency** fails the build:

```text
Invoice.java:22: error: Invoice.total is Money, which needs a currency to be
  stored in one column. Add @InCurrency("NGN") (with your currency) for a
  numeric column of total. For amounts in several currencies, use two
  components, BigDecimal totalAmount and Currency totalCurrency, in columns
  total_amount and total_currency.
```

**A column with fewer decimals than the currency**:

```text
Invoice.java:22: error: invoices.total is numeric(12,0), but Invoice.total is
  in NGN, which has 2 decimals. Change the column to numeric(19,2) in a new
  migration (`marlin g migration` drafts it).
```

**A JSON mode that doesn't exist**. The app doesn't start:

```text
Couldn't start: marlin.money.json is "cents", but it's decimal-string
  ({"amount": "1250.00"}) or minor-units ({"amount": 125000}). Set one of
  them.
```

## Related pages

- [Validation](../overview/validation-and-binding.md): the other constraint annotations
- [TypeScript client](../apis/typescript-client.md): the types a frontend gets
- [OpenAPI](../apis/openapi.md): the API document
- [Entities](../data/entities.md): records stored in tables
