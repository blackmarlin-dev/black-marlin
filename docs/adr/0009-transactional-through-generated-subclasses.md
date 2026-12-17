# 0009. @Transactional through generated subclasses

**Status:** accepted · **Date:** 2026-12-17

## Decision
For a provider with `@Transactional` methods, the processor generates
`<Class>_Transactional extends <Class>`. It overrides each transactional method to call
`Transactions.inTransaction(() -> super.method(...))`. The wiring creates the subclass and
registers it under the original type. `Transactions` is a small interface in core; marlin-data's
`Db` implements it. The open transaction is held in a `ScopedValue`, so every `Db` call inside it
joins it.

To make `Db` satisfy a `Transactions` dependency, the processor now resolves a dependency on an
interface or superclass to the one available provider of that type. An exact match wins. Two
candidates fail the build, naming both.

The processor also generates interceptors for `@Idempotent` routes (stored in memory by default,
behind an `IdempotencyStore` interface) and for `@UseInterceptors`.

## Why
- **ADR 0002 rules out proxies and reflection in wiring.** A generated subclass is plain Java
  that anyone can read and step through in a debugger.
- **Self-calls work.** `this.other()` dispatches to the override, so a transactional method
  calling another joins its transaction. Spring's proxies miss that case.
- **Transaction state.** `ScopedValue` (final in Java 25) holds the transaction, the way
  `RequestScope` holds the request. Nothing leaks across virtual threads.
- **Interface injection.** Resolving to the one provider of a type is also what hexagonal
  layouts need (ports bound to adapters), and it stays a compile-time decision.

## Consequences
- Transactional classes and methods can't be `final` or `private`, and the class can't come from
  a `@Provides` method. Each case is a build error that names the fix.
- Only providers and controllers listed in a module get transactions. A `@Transactional` class
  that no module lists gets a warning.
- Propagation is "join or start". An inner method can't open a separate transaction yet, and a
  failure that the outer method catches doesn't mark the transaction for rollback.
- A method returning `Promise` or another async type can't be `@Transactional`.
- Interface injection has one rule: exactly one provider of the type. When there are two, inject
  the class you want, or wait for explicit bindings (planned with the hexagonal layout).
