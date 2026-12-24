---
title: Webhooks
---

# Webhooks

marlin-webhooks covers both directions:

- **Sending:** your app tells its subscribers when something happens, such as an order being paid.
  Each delivery is signed, and failed ones are retried.
- **Receiving:** your app accepts webhooks from other services, such as Stripe or GitHub, and
  checks each signature before the handler runs.

```bash
marlin add postgres queue security   # if the app doesn't have them yet
marlin add webhooks
```

`marlin add webhooks` adds the dependency and writes these files:

- the `marlin_webhooks` migration;
- `webhooks/WebhooksModule`, which provides `Webhooks`;
- `WebhookEndpointsController` and its test, in the layout's controller folder.

Deliveries go through the `webhooks` queue, so the app needs marlin-queue.

## Sending events

Inject `Webhooks` and send an event by name, with its data:

```java
public class Orders {

    private final Webhooks webhooks;

    public Orders(Webhooks webhooks) {
        this.webhooks = webhooks;
    }

    public void markPaid(Order order) {
        // ...
        webhooks.send("order.paid", new OrderPaid(order.id(), order.total()));
    }
}
```

Every enabled endpoint subscribed to `order.paid` gets a delivery. An endpoint's list of events
can hold:

- exact names, such as `order.paid`;
- wildcards: `order.*` matches every order event, and `*` matches all events.

If you call `send` inside a transaction, nothing goes out unless the transaction commits.

Each delivery is a `POST` with this JSON body:

```json
{"type": "order.paid", "timestamp": "2026-12-24T09:00:00Z", "data": {"orderId": "o-1", "total": 4200}}
```

It carries the [Standard Webhooks](https://www.standardwebhooks.com) headers, so subscribers can
verify it with any Standard Webhooks library:

| Header | Value |
| --- | --- |
| `webhook-id` | The delivery's id. It stays the same on every attempt, so receivers can spot a repeat. |
| `webhook-timestamp` | When the attempt was sent, in seconds. |
| `webhook-signature` | `v1,<base64>`: an HMAC-SHA256 of `id.timestamp.body` with the endpoint's secret. |

### Retries and failing endpoints

A response other than 2xx is retried with backoff: 8 attempts by default, starting 30 seconds
apart and doubling. Redirects aren't followed. If a delivery fails every attempt, it counts
against its endpoint. The endpoint is turned off in either of these cases:

- `disable-after` deliveries in a row fail (5 by default);
- it answers `410 Gone`, which turns it off at once.

A success sets the count back to zero. Turning an endpoint off is logged and audited, and the
subscriber can turn it back on.

```yaml
marlin:
  webhooks:
    attempts: 8
    backoff: exponential 30s
    timeout: PT10S
    disable-after: 5
    rotation-overlap: P1D   # the old secret also signs this long after a rotation
    retention: P30D         # deliveries older than this are deleted
```

### Endpoints

`WebhookEndpointsController` is yours to edit. It's limited to the `admin` role at first; change
`@Roles` to whoever manages webhooks in your app.

| Route | Does |
| --- | --- |
| `GET /webhooks/endpoints` | Lists the endpoints. |
| `POST /webhooks/endpoints` | Adds one: `{"url", "events", "description"}`. The answer holds its secret, which is shown only this once. |
| `GET`, `PATCH`, `DELETE /webhooks/endpoints/{id}` | Reads, changes or deletes one. `{"enabled": true}` turns a disabled endpoint back on. |
| `POST /webhooks/endpoints/{id}/rotate-secret` | Gives it a new secret. The old one keeps signing for `rotation-overlap`. |
| `GET /webhooks/endpoints/{id}/deliveries` | Lists its deliveries, newest first, with each one's status, last response and error. |
| `POST /webhooks/deliveries/{id}/redeliver` | Sends a delivery again, with the same `webhook-id`. |

Secrets are encrypted in the database with the `marlin.encryption` keys. Create a key for each
profile:

```bash
marlin secrets set marlin.encryption.keys.k1 --generate --profile dev
```

The app's customers choose the URLs, so in dev and test the app accepts any address. In other
profiles, endpoint URLs:

- must use `https`;
- must point to a public address. Loopback, private networks, link-local addresses such as cloud
  metadata services, and other internal addresses are refused when the endpoint is added and again
  before each delivery.

`require-https` and `allow-private-addresses` change these rules.

### Tenants

With tenancy, pass the current tenant to the builder in `WebhooksModule`:

```java
return Webhooks.builder(new DatabaseWebhookStore(db), queues).fromConfig(config).tenant(tenants::current).build();
```

Each tenant then sees only its own endpoints, and an event sent during a tenant's request goes
only to that tenant's endpoints.

## Receiving webhooks

Put `@VerifyWebhook` on a `@Public` route, and set the sender's secret under
`marlin.webhooks.incoming`:

```java
@Public
@Post("/webhooks/stripe")
@VerifyWebhook("stripe")
public void stripe(@Body StripeEvent event) {
    // only runs for a correctly signed, recent request
}
```

```yaml
marlin:
  webhooks:
    incoming:
      stripe:
        secret: ${STRIPE_WEBHOOK_SECRET}
```

The signature is checked before the handler runs:

- A missing or wrong signature gets `401`.
- A timestamp older than `tolerance` gets `401`. The tolerance is five minutes by default.
- A repeat of a delivery that was already handled gets `200` with `{"duplicate": true}`, and the
  handler doesn't run again. This means a captured request can't be replayed.
- If the handler throws, the delivery isn't remembered, so the sender's retry runs it again.

Repeats are spotted through the app's idempotency store, which uses Redis when the app has it.
Each delivery is remembered for `remember`, a day by default.

The build checks that each `@VerifyWebhook` route is `@Public`. Senders don't sign in; the
signature is what proves who sent the request. If a secret is missing, the app fails at startup
with an error naming the setting to add. `marlin config check` catches it too.

| Scheme | Checks |
| --- | --- |
| `standard` | Standard Webhooks headers, as Svix, Clerk, Resend and Marlin itself send them. |
| `stripe` | `Stripe-Signature`, with its timestamp. |
| `github` | `X-Hub-Signature-256`; `X-GitHub-Delivery` identifies repeats. |
| `paystack` | `x-paystack-signature`, an HMAC-SHA512 of the body. |
| `hmac` | Your own scheme: `header`, `algorithm` (`sha256`, `sha512` or `sha1`), `encoding` (`hex` or `base64`), `prefix` and an optional `id-header`. |

The scheme comes from the name, as in `@VerifyWebhook("stripe")`, or from `scheme`. While
rotating a secret, put the old one in `previous-secret`.

```yaml
marlin:
  webhooks:
    incoming:
      partner:
        scheme: hmac
        secret: ${PARTNER_WEBHOOK_SECRET}
        header: X-Partner-Signature
        prefix: "sha256="
        id-header: X-Partner-Delivery
```

## Testing

To test a receiving route, sign the request as the sender would. For Standard Webhooks, use
`StandardWebhooks.sign(List.of(secret), id, timestamp, body)`. Put a test secret in
`application-test.yml`.
