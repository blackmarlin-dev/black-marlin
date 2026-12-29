# 0089. In-process events between modules

**Status:** Built · **Date:** 2026-12-29 · **Builds on:** [0009](0009-transactional-through-generated-subclasses.md), [0020](0020-queue-with-postgres-redis-and-memory-stores.md), [0036](0036-kafka-events-and-outbox.md), [0076](0076-trace-context.md)

## Context
Inside one app, modules often have to react to each other. When an order is placed, the mail module
sends a receipt, loyalty awards points and stats count the sale. Today the orders module has two
ways to make that happen:
- **Inject each module's service and call it.** Orders then depends on every module that cares,
  and grows with each new one.
- **Publish a Kafka event (ADR 0036).** That needs a broker for what is a call inside one process,
  and the event leaves the app.

NestJS has `@nestjs/event-emitter`: `eventEmitter.emit("order.created", payload)` and
`@OnEvent("order.created")`. Spring has `ApplicationEventPublisher` with `@EventListener`, and
`@TransactionalEventListener` for after the commit. Quarkus has CDI's `Event.fire` and `@Observes`.

NestJS's events are named by strings, and their payloads aren't checked. Listeners run in the
middle of a transaction that might still roll back, so a receipt can go out for an order that was
never saved.

## Decision

### EV1. Events are records; listeners are methods
```java
public record OrderPlaced(UUID orderId, String customerEmail, Money total) {
}
```
```java
@Injectable
public class Receipts {

    @OnEvent(after = After.COMMIT)
    void send(OrderPlaced event) {
        ...
    }
}
```
```java
appEvents.emit(new OrderPlaced(order.id(), order.email(), order.total()));
```
- A listener takes one parameter: the event's type. A sealed interface lets one listener take a
  family of events, such as `OrderEvent`.
- The processor finds the listeners and generates a dispatcher for each event type: direct calls
  in a fixed order (`@OnEvent(order = ...)`, then by class name). There's no reflection and no
  string names to mistype. The build fails for a listener with no parameter or more than one.
- `AppEvents` is the name, since `Events` is marlin-kafka's.

### EV2. When a listener runs
- **Now (the default):** on the caller's thread, inside its transaction, before `emit` returns.
  An exception goes to the caller and rolls the transaction back, as a direct call would.
- **`after = After.COMMIT`:** once the transaction commits, through `Db.afterCommit`. It doesn't
  run on a rollback. Outside a transaction it runs at once.
- **`async = true`:** on a virtual thread after `emit` returns, or after the commit with
  `After.COMMIT`. A failure is logged with the event and the listener, and the caller never sees it.

### EV3. Not durable, and said so
An event is lost if the process stops between the commit and an `After.COMMIT` or async listener.
Work that must happen goes into the queue (ADR 0020) or Kafka's outbox (ADR 0036) inside the
transaction. A listener can do that itself:

```java
@OnEvent
void award(OrderPlaced event) {
    loyaltyJobs.add(new AwardPoints(event.orderId()));   // a queue job, in the same transaction
}
```

The docs put this first, so in-process events aren't mistaken for messaging.

### EV4. Tracing, tests and the Dev UI
- Listeners run under the emitter's trace (ADR 0076), so a slow listener shows up in the request
  that emitted the event.
- `TestApp` records events: `app.appEvents().emitted(OrderPlaced.class)`. A test can replace a
  listener the way it overrides a provider.
- Events and their listeners go into `marlin-metadata.json`, and a Dev UI section lists them with
  recent emits and async failures.
- A listener that emits an event, which runs a listener that emits it again, stops at a depth of
  16 and names the cycle.

## Not doing
- String names and wildcards such as EventEmitter2's `order.*`. Types and sealed interfaces do
  the same job and are checked by the compiler.
- Delivery to other instances or apps: that's Kafka, or `EventChannels` for browsers.
- Persisting events or replaying them later.

## Phases
1. EV1 to EV3 with the processor checks and `TestApp` recording.
2. Metadata, the Dev UI section and the cycle limit's diagnostics.

## Consequences
- Modules react to each other without depending on each other, inside one process.
- Running after the commit is one setting, so the "email for a rolled-back order" bug is easy to
  avoid.
- One more processor feature: `marlin-metadata.json`, `cli/src/metadata.rs` and the OpenAPI builder
  change together, per AGENTS.md.

## Phase 1 as built (2026-12-29)

- The module is `marlin-events`, added with `marlin add events`, as core stays small. `AppEvents`
  is created on first use from the container, as `Caches` is, so any provider injects it.
- The settings are `@OnEvent(when = OnEvent.When.NOW | AFTER_COMMIT, async, order)`, not
  `after = After.COMMIT`: the same three choices, under names that read as English.
- The wiring registers each listener as one line, `AppEvents.of(c).on(OrderPlaced.class, event
  -> receipts.send(event), ...)`, instead of generating a dispatcher class per event type. The
  listeners for an event's class are found once (its own type, or an interface it implements)
  and kept.
- `AFTER_COMMIT` goes through core's `Transactions.afterCommit`, so it works with marlin-data's
  `Db` without depending on it. A checked exception from a `NOW` listener comes out as
  `ListenerException`; unchecked ones come out as thrown, so status mappings still apply.
- Async listeners run on a virtual thread in the emitter's trace (ADR 0076).
- Tests record with `appEvents.record()`, an `AutoCloseable` with `of(type)` and `all()`, instead
  of a `TestApp` method, so marlin-testing doesn't depend on marlin-events.
- The cycle limit (16) was built in phase 1. Phase 2 keeps metadata and the Dev UI section.
- Processor checks, each with a failing-build test in `AppEventListenersTest`: public and not
  static, returns void, one parameter, a class without type arguments, not `Object`, not on a
  controller; an unlisted provider is a warning.

## Phase 2 as built (2026-12-29)

- The processor writes `appEvents` to `marlin-metadata.json`: each event type with its wired
  listeners (`source`, `when`, `async`, `order`). `cli/src/metadata.rs` reads it, and
  `marlin explain <module>` lists what the module's providers listen to, in the order they run.
  The OpenAPI and AsyncAPI builders are unchanged: these events never leave the process, so
  they aren't part of any API.
- The Dev UI's section is **App events**, beside the Kafka **Events** section. marlin-events'
  `EventsFeature` serves `/_marlin/api/app-events` when the Dev UI is on, and only then does
  `AppEvents` keep anything: the last 50 emits (type, `toString()` up to 300 characters, how
  many listeners, trace id), emits counted by class, and the failures of async and after-commit
  listeners. Outside the Dev UI an emit keeps nothing.
- The cycle message names the listeners that go round, from the last one that took an event of
  the same class: "Ping → Listeners#pong, then Ping again". The depth now counts nested
  listener runs on the thread rather than nested emits, which is the same for a cycle.
- Tests: `AppEventsTest` for the message, the section's data with a failing async listener, and
  nothing kept without the Dev UI; `AppEventListenersTest` for the metadata; a CLI test for
  reading it. The section was checked in a browser in light, dark and at 390 px wide.
