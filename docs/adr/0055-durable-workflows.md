# 0055. Durable workflows

**Status:** proposed, after launch · **Date:** 2026-12-22 · **Builds on:** [0020](0020-queue-with-postgres-redis-and-memory-stores.md), [0036](0036-kafka-events-and-outbox.md), [0054](0054-locks-and-leader-election.md)

## Context
Some business processes span minutes to weeks and several systems: take payment, reserve stock,
ship, wait for delivery, then invoice; undo the earlier steps if a later one fails. NestJS's
reliability docs describe workflows for this, and dedicated engines (Temporal, Camunda, AWS Step
Functions) exist.

Marlin has the building blocks: queue jobs with delays, retries and permanent failures
(marlin-queue on Postgres, Redis or memory), the scheduler, Kafka events with the outbox and
dead-letter topics, and, with ADR 0054, locks. Today a developer chains them by hand: each job
enqueues the next and stores progress in their own table. That works, but nothing shows where a
process is, resumes it correctly after a crash, or undoes completed steps.

The hard part of "durable execution" engines is replaying ordinary code deterministically, which
needs a special runtime and rules about what code may do. Marlin can do something simpler and
readable: a workflow as named steps whose state is saved after each one.

## Decision
- A workflow is a class with `@Workflow("shipping")`, a state record, and `@Step` methods. Each
  step takes the state and returns what happens next:

  ```java
  @Workflow("order-fulfilment")
  public class Fulfilment {
      @Step(first = true) public Next charge(OrderState s) { payments.charge(s.orderId()); return Next.to("reserve"); }
      @Step public Next reserve(OrderState s) { stock.reserve(s.orderId()); return Next.to("ship"); }
      @Step public Next ship(OrderState s) { return Next.to("invoice").after(Duration.ofDays(1)); }
      @Step public Next invoice(OrderState s) { return Next.done(); }

      @Compensate("charge") public void refund(OrderState s) { payments.refund(s.orderId()); }
  }
  ```

  `Next.to(step)`, `.after(duration)`, `Next.await("delivered")` (wait for a signal),
  `Next.done()`, or a new state with `Next.to(step, newState)`.
- `workflows.start(Fulfilment.class, new OrderState(id))` starts one; `workflows.signal(id,
  "delivered", payload)` resumes one waiting for a signal. Starting can take part in the caller's
  transaction, like the outbox.
- Each step runs as a queue job, with the queue's retries and backoff; the state and the current
  step are saved in the same store after each step, so a crash resumes at the step that didn't
  finish. Steps run at least once and must be safe to repeat; the guide shows idempotency keys.
- A step that fails permanently runs the compensations of the completed steps in reverse order,
  then marks the workflow failed.
- The processor checks the graph: every `Next.to` names a step, there's one first step, each
  compensation names a step, the state is a record. The Dev UI shows each workflow's steps as a
  diagram and each running instance's position, history and state, with retry and cancel.

## Phases
1. Steps, delays, state, retries and compensation on the Postgres queue store; the processor
   checks.
2. Signals, the Redis and MongoDB stores, the Dev UI.

## Not doing
- Replaying arbitrary code (Temporal's model) or BPMN diagrams.
- Workflows spanning several apps; each app runs its own, and they talk through events.

## Consequences
- Long processes become visible and resumable without a separate engine to run.
- Developers must keep steps idempotent; the model makes that clear rather than hiding it.
- marlin-queue gains a new kind of job, and its stores a state table or collection.
