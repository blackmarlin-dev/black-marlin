# 0079. The risk engine, every part the developer's choice

**Status:** Proposed, after launch · **Date:** 2026-12-27 · **Builds on:** [0059](0059-devices-and-risk.md), [0026](0026-second-factors-and-one-time-codes.md)

## Context
ADR 0059 planned risk for phase 2: `RiskSignal` providers, per-action thresholds,
`@RiskCheck`, `risk.assess` and `marlin_risk_events`. Phase 1 (devices and network) is built.
Fraud needs differ widely: a blog wants nothing, a shop wants card-testing protection, a fintech
wants velocity rules, lists and a model score. A fraud feature that switches itself on, or
that adds latency to every request, would break "pay only for what you use".

This ADR settles how phase 2 is built and makes the rule explicit: **nothing runs unless the
developer turns it on, and each part turns on separately.**

## Decision

### Off until chosen
- `marlin add risk` adds `marlin-risk` and writes its table. Without it, no class loads and no
  check runs.
- With it installed, `marlin.risk.enabled` (default `true` once added) switches the whole
  engine, so an environment can turn it off without a rebuild. Each signal, list and hook has
  its own `enabled` flag, and the sign-in, sign-up and refresh checks each have one too
  (`marlin.risk.checks.sign-in: true`). Routes take part only with `@RiskCheck`.
- `marlin.risk.mode: observe` scores and records decisions but enforces none, so a team can
  watch what the engine would do before it blocks anyone. `enforce` acts on them.

### Parts
1. **Signals** from ADR 0059 (new device, Tor or VPN, failed sign-ins, new country, impossible
   travel), each with a weight.
2. **Velocity counters.** Rules in configuration count events per key in a sliding window:
   ```yaml
   marlin:
     risk:
       velocity:
         card-testing: { action: payment.send, per: device, max: 5, window: 10m, score: 60 }
         signup-burst: { action: sign-up, per: ip, max: 3, window: 1h, score: 40 }
   ```
   Counters live in Redis when the app has it, otherwise in Postgres, and never in memory in
   prod (a single instance would see only its own share).
3. **Block and allow lists** for IPs and ranges, emails and email domains, devices, accounts
   and countries, in a table edited through `RiskLists` or the Dev UI. Allow wins over block
   only for the entries a developer marks so.
4. **Model score hook.** `RiskModel` is an interface an app implements to score an action with
   its own model or a vendor (Sift, Stripe Radar, a marlin-ai prompt). It runs with a timeout
   (`marlin.risk.model.timeout`, default 300 ms); on timeout or error the decision falls back to
   the other signals, and that is recorded.
5. **Review queue.** `review` decisions land in `marlin_risk_events`; `RiskEvents` lists,
   resolves and labels them (fraud or fine), and the labels feed weights tuning later.

### Decisions
- The total score maps to `allow`, `step-up`, `review` or `deny` by the action's thresholds, as
  ADR 0059 describes. `deny` answers 403 with a problem that names no signal; the event records
  each signal's score and reason.
- `@RiskCheck("payment.send")` generates an interceptor (no reflection). `risk.assess(action,
  details)` returns the decision for code paths that aren't routes.
- In dev, `X-Marlin-Risk-Test: <signal>=<score>` forces scores; prod ignores it.

### Privacy
The retention, rounding and no-fingerprinting rules of ADR 0059 apply. Lists and counters store
hashes of emails where an exact value isn't needed.

## Not doing
- A machine-learning model of Marlin's own; the hook lets apps bring one.
- Card or payment network integrations; those belong to the payments battery.

## Consequences
- An app pays nothing for fraud features until it adds them, and then only for the parts it
  turns on.
- Observe mode makes adoption safe: decisions can be checked against real traffic before they
  block anyone.
