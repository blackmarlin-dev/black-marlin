---
title: Audit events
---

# Audit events

Marlin records security events as they happen, to the `dev.blackmarlin.audit` logger: successes
at INFO, failures and denials at WARNING. With JSON logs each event is a line with its fields:

```json
{"time":"2026-12-18T09:12:44.101Z","level":"WARN","logger":"dev.blackmarlin.audit","requestId":"9c1e40aa",
 "message":"account.sign-in failure","action":"account.sign-in","outcome":"failure",
 "target":"3b0c…","request":"POST /auth/sign-in","ip":"203.0.113.7","method":"token","reason":"wrong-password"}
```

| Action | Outcome | When |
| --- | --- | --- |
| `account.register` | success, failure (`email-taken`) | An account is created |
| `account.sign-in` | success; failure (`wrong-password`, `unknown-account`); denied (`locked`, `disabled`) | Every password check, by token or session (`method`) |
| `account.locked` | denied | Too many wrong passwords lock the account |
| `account.refresh-token-reused` | denied | A replaced refresh token came back; that sign-in is revoked |
| `account.sign-out`, `account.sign-out-everywhere` | success | Tokens and sessions are revoked |
| `account.password-change` | success, failure (`wrong-password`) | |
| `account.roles-change`, `account.disabled`, `account.enabled` | success | |
| `api-key.issued`, `api-key.revoked` | success | Issued keys; the key itself is never recorded |
| `access.role-granted`, `access.permission-granted`, … | success | Every `AccessAdmin` change |
| `access.denied` | denied | A 403 for a missing role, permission, group or rule |
| `session.csrf-rejected` | denied | A cookie request without the right `X-CSRF-Token` or `_csrf` field |
| `rate-limit.exceeded` | denied | The first refusal of a burst, not every one |

Each event carries the caller (`actor`) when signed in, what it was done to (`target`), the
request, its id and the client address. Events never hold passwords, tokens or keys, and a
sign-in with an unknown email doesn't record the email: people type passwords into the wrong
field. A 401 for a missing credential isn't recorded; it's an ordinary request without sign-in.

Record your own with the same fields:

```java
Audit.success("order.refunded", order.id().toString(), Map.of("amount", amount));
```

To keep them in the database, beside the data changes, list them in config. With
`marlin add audit` they're written to `marlin_audit_log`, where `AuditLog` reads them (see
[security events](../data/audit-logs.md#security-events)):

```yaml
marlin:
  audit:
    events: [account.sign-in, account.roles-change]   # or: all
```

To keep events somewhere else as well, such as a SIEM, provide an `AuditSink`:

```java
@Provides
static AuditSink auditTable(Db db) {
    return event -> db.update("insert into audit_events (at, action, outcome, actor, target, ip) values (?, ?, ?, ?, ?, ?)",
        event.at(), event.action(), event.outcome().label(), event.actor(), event.target(), event.ip());
}
```

Sinks run on the request's thread; a slow destination should queue. A sink that throws is
logged and doesn't fail the request. Set `marlin.audit.log: false` when a sink keeps the events
and the log shouldn't. In tests, provide a sink that keeps events in a list and assert on it.

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| Actuator's `AuditEventRepository` and `AuthenticationAuditListener` | Nothing built in | Events for sign-ins, denials and access changes, on by default |
| `AuditApplicationEvent` | Your own logger calls | `Audit.success(...)`, `Audit.failure(...)` |
| A custom `AuditEventRepository` | A logger transport | An `AuditSink` provider |

Who changed a row is a different kind of record: `@CreatedBy` and `@UpdatedBy` keep it on the
row itself; see [who changed a row](../data/entities.md#who-changed-a-row).

## Related pages

- [Audit logs](../data/audit-logs.md): data changes, entries the app writes and stored events
- [Logging](../techniques/logging.md): JSON logs and the request id each event carries
- [Accounts and sessions](accounts.md): the sign-ins and changes recorded
- [Authorization](access-rules.md): `access.denied` and `AccessAdmin` changes
