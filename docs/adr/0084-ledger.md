# 0084. A double-entry ledger in `marlin-ledger`

**Status:** proposed, after launch · **Date:** 2026-12-27 · **Builds on:** [0036](0036-kafka-events-and-outbox.md), [0061](0061-audit-logs-on-data.md), [0079](0079-risk-engine.md), [0083](0083-money-and-currency.md)

## Context
Wallets, lending, payouts, escrow and marketplaces all keep balances, and most keep them as a
`balance` column that code adds to and subtracts from. That breaks in known ways:

- Two requests update the same balance at once and one update is lost, or a balance goes
  negative between a check and a write.
- A retried request moves money twice.
- A correction overwrites history, so last month's balance can't be shown again.
- Money appears or disappears: a debit was written and its credit failed.
- Nobody can say why a balance is what it is.

Double-entry bookkeeping solves these: every movement is a transaction of postings whose
amounts sum to zero in each currency, entries are never changed, and a balance is the sum of an
account's postings. Teams build it once, usually late and under pressure. With `Money` (ADR
0083), the outbox (ADR 0036) and the risk engine (ADR 0079), Marlin has the parts to offer it.

## Decision

### 1. A module, `marlin-ledger`
`marlin add ledger` adds it and marlin-money, its migration and a `LedgerModule` export. It
needs marlin-data on Postgres first (ADR 0048 brings MySQL and Oracle in turn; MongoDB isn't
supported, since postings and balances must change in one transaction with row locks).

### 2. Accounts
```java
Account wallet = ledger.open(AccountSpec.of("wallet:" + userId, ngn)
    .type(AccountType.LIABILITY)   // what the business owes the user
    .noOverdraft());               // its balance can't go below zero
```
- An account has a unique code the app chooses, one currency, a type (asset, liability,
  equity, income, expense), which says which side increases it, and a rule: `noOverdraft()`,
  `overdraftLimit(Money)`, or no limit.
- Tenant-scoped when the app uses tenancy (`@TenantId`, as entities are).
- Accounts are closed, never deleted.

### 3. Transfers: postings that balance
```java
LedgerTransaction tx = ledger.transfer(Transfer.of("payout-" + payoutId)   // idempotency key
    .debit(wallet, Money.of("5000.00", ngn))
    .credit(payoutsClearing, Money.of("4950.00", ngn))
    .credit(feeIncome, Money.of("50.00", ngn))
    .meta("payoutId", payoutId.toString()));
```
- **The postings must sum to zero in each currency**, or `transfer` throws before writing,
  naming each currency and how far off it is. Several currencies in one transaction need an
  FX account in each, which the docs show.
- **The key makes it once-only.** A second transfer with the same key and the same postings
  returns the first transaction; with different postings it's a 409 naming the key.
- **Overdraft rules hold under concurrency.** The accounts' balance rows are locked in a fixed
  order (by id) inside the transaction, so two transfers can't both spend the same money and
  can't deadlock each other.
- **Inside the caller's transaction** when there is one (`@Transactional`), so a transfer and
  the order it pays for commit or roll back together.
- Postings and transactions are append-only: the tables have no update or delete path in the
  module, and the migration revokes `UPDATE` and `DELETE` on them from the app's role when it can.

### 4. Corrections are reversals
`ledger.reverse(tx, "duplicate charge")` writes a new transaction with every posting negated,
linked to the original. The original stays. Partial refunds are new transfers.

### 5. Balances
- `ledger.balance(account)` reads a balance row kept in the same transaction as each posting,
  so it costs one read. `ledger.balance(account, at)` sums postings up to a time, for statements
  and audits.
- **Holds** for authorisations: `ledger.hold(wallet, amount, "card-auth-" + id, expiresAt)`
  reserves without moving money; `available` is balance minus holds; a hold is captured (into a
  transfer) or released, and released when it expires.
- `ledger.statement(account, from, to)` pages through postings with running balances.

### 6. Checking the books
- A scheduled check (`@Every`, off in tests) recomputes balances from postings and compares them
  with the balance rows and with zero per currency across all accounts. A difference raises an
  audit event and a metric, and the Dev UI shows it.
- `marlin ledger check` runs the same check from the command line.

### 7. Events, audit and risk
- Each transaction publishes `ledger.transaction-posted` through the outbox when the app has
  Kafka, so it's sent only if the transaction commits.
- Every transfer, reversal and hold is an audit event with who and why (ADR 0061).
- `Transfer` runs the risk engine's checks first when the app has it (ADR 0079), in observe or
  enforce mode as configured.

### 8. Dev UI and API
- A Ledger section: accounts with balances and holds, a transaction with its postings and
  reversal, and the books check.
- No HTTP routes are added. Apps expose what their users may see, with their own access rules.

## Plan
After ADR 0083's phase 2, in phases:
1. Accounts, transfers with idempotency and overdraft rules, reversals, balances, the
   migration, and concurrency tests against Postgres (many transfers at once on one account).
2. Holds, statements, balances at a time, the books check and `marlin ledger check`.
3. Outbox events, audit events, risk checks and the Dev UI section.

## Not doing
- A general accounting package: no chart-of-accounts templates, invoices, tax or reports.
- MongoDB storage (Decision 1).
- Changing a posted transaction, or deleting one.
- An HTTP API for the ledger (Decision 8).
- Exchange rates: a multi-currency transfer is posted with the rate the app chose (ADR 0083).

## Consequences
- An app gets balances that can't be double-spent or lost, history that can be replayed, and
  an answer to "why is this balance what it is".
- Every balance change costs a row lock on the accounts involved; a very busy single account
  (a platform fee account) becomes a hot row. The docs show splitting it into several accounts
  that the books check adds up.
- The module owns tables an app can't edit freely, by design.
