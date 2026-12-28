---
title: Webhooks (sending and receiving)
---

# Webhooks

marlin-webhooks covers both directions:

- **Sending:** your app tells its subscribers when something happens, such as a bookmark being
  saved. Each delivery is signed with the [Standard Webhooks](https://www.standardwebhooks.com)
  scheme, and failed ones are retried.
- **Receiving:** your app accepts webhooks from other services, such as Stripe, GitHub or
  Paystack, and checks each signature before the handler runs.

## Quick start

```bash
marlin add postgres queue security   # if the app doesn't have them yet
marlin add webhooks
```

```text
Updated build.gradle.kts
Updated src/main/resources/application.yml
Created src/main/resources/db/migration/V10__marlin_webhooks.sql
Created src/main/java/com/example/shelf/webhooks/controller/WebhookEndpointsController.java
Created src/test/java/com/example/shelf/webhooks/controller/WebhookEndpointsControllerTest.java
Created src/main/java/com/example/shelf/webhooks/WebhooksModule.java
Updated src/main/java/com/example/shelf/AppModule.java
```

`webhooks/WebhooksModule` provides `Webhooks`. Deliveries go through the `webhooks` queue, so
the app needs marlin-queue. Endpoint secrets are encrypted, so create a key for each profile, and
run `marlin db sync` as it asks:

```bash
marlin secrets set marlin.encryption.keys.k1 --generate --profile dev
marlin db sync
```

## Sending events

Inject `Webhooks` and send an event by name, with its data. The shelf app from
[First steps](../introduction/first-steps/index.md) tells subscribers each time a bookmark is
saved:

```java
package com.example.shelf.bookmarks.service;

import com.example.shelf.bookmarks.entity.Bookmark;
import dev.blackmarlin.annotations.Injectable;
import dev.blackmarlin.webhooks.Webhooks;
import java.util.UUID;

/** Tells the endpoints subscribed to bookmark.saved, such as an analytics service. */
@Injectable
public class BookmarkWebhooks {

    /** The event's data, as subscribers receive it. */
    public record BookmarkSaved(UUID id, String url, String title) {
    }

    private final Webhooks webhooks;

    public BookmarkWebhooks(Webhooks webhooks) {
        this.webhooks = webhooks;
    }

    public void saved(Bookmark bookmark) {
        var data = new BookmarkSaved(bookmark.id(), bookmark.url(), bookmark.title());
        webhooks.send("bookmark.saved", data);
    }
}
```

`BookmarksController.create` calls `webhooks.saved(saved)` after saving. Every enabled endpoint
subscribed to `bookmark.saved` gets a delivery. An endpoint's list of events can hold:

- exact names, such as `bookmark.saved`;
- wildcards: `bookmark.*` matches every bookmark event, and `*` matches all events.

If you call `send` inside a transaction, nothing goes out unless the transaction commits.

Each delivery is a `POST`. This one was captured by a test's stub server:

```text
POST /hooks
Content-Type: application/json
User-Agent: Marlin-Webhooks
Webhook-Id: msg_49cf5dd422eba9e749be01850c233c83
Webhook-Timestamp: 1798342340
Webhook-Signature: v1,3D97rSMTRDpvBrRk8OvtX8ZUL5U41qKbGsJ1F3J/pPU=

{"type":"bookmark.saved","timestamp":"2026-12-27T03:32:20.744411Z",
 "data":{"id":"01a2b58e-7071-7a6f-94eb-e5ea3b538547","url":"https://openjdk.org/jdk",
 "title":"JDK"}}
```

The body is one line; it's wrapped here to fit. Subscribers can verify it with any Standard
Webhooks library:

| Header | Value |
| --- | --- |
| `webhook-id` | The delivery's id. It stays the same on every attempt, so receivers can spot a repeat. |
| `webhook-timestamp` | When the attempt was sent, in seconds. |
| `webhook-signature` | `v1,<base64>`: an HMAC-SHA256 of `id.timestamp.body` with the endpoint's secret. |
| `traceparent` | The [trace](tracing.md) the event was sent in, with a span for this delivery. A subscriber that reads W3C Trace Context joins it. |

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
return Webhooks.builder(new DatabaseWebhookStore(db), queues).fromConfig(config)
    .tenant(tenants::current).build();
```

Each tenant then sees only its own endpoints, and an event sent during a tenant's request goes
only to that tenant's endpoints.

## Receiving webhooks

Put `@VerifyWebhook` on a `@Public` route, and set the sender's secret under
`marlin.webhooks.incoming`. The shelf app hears from GitHub when a release is published:

```java
package com.example.shelf.github.controller;

import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.webhooks.VerifyWebhook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** GitHub calls this when a release is published in a repository it's set up on. */
@Public
@Controller("/webhooks/github")
public class GithubWebhooksController {

    public record Repository(String name) {
    }

    public record Release(String name) {
    }

    public record ReleaseEvent(String action, Release release, Repository repository) {
    }

    private static final Logger log =
        LoggerFactory.getLogger(GithubWebhooksController.class);

    @Post
    @VerifyWebhook("github")
    public void release(@Body ReleaseEvent event) {
        log.info("{} {} {}",
            event.repository().name(), event.release().name(), event.action());
    }
}
```

```yaml
marlin:
  webhooks:
    incoming:
      github:
        secret: ${GITHUB_WEBHOOK_SECRET}
```

A signed delivery runs the route, a repeat of it doesn't, and a forged one is refused:

```text
INFO  github.controller.GithubWebhooksController  shelf v1.0 published
POST  /webhooks/github  204  18 ms
POST  /webhooks/github  200  5.7 ms
WARN  marlin.webhooks  Refused a github webhook: The webhook's signature doesn't match.
  If every delivery is refused, check that marlin.webhooks.incoming.github.secret is the
  secret the sender signs with.
POST  /webhooks/github  401  4.4 ms  The webhook's signature doesn't match.
```

The repeat answers `{"duplicate":true}`. The refusal is also an
[audit event](../security/audit-events.md), `webhook.rejected`.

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

To test sending, point an endpoint at a `StubServer`, save a bookmark, wait for the queue, and
check the delivery's signature with `StandardWebhooks.verify`:

```java
package com.example.shelf.bookmarks.controller;

import static com.example.shelf.bookmarks.controller.BookmarksControllerTest.signedIn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.shelf.AppModule;
import dev.blackmarlin.queue.Queues;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.StubServer;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestUser;
import dev.blackmarlin.webhooks.StandardWebhooks;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class BookmarkWebhooksTest {

    @Test
    void aSubscriberGetsASignedDelivery(TestClient client, Queues queues)
            throws Exception {
        try (StubServer analytics = StubServer.start()) {
            analytics.on("POST", "/hooks").reply(204);
            var admin = client.as(TestUser.of("ops").roles("admin"));
            var endpoint = Map.of("url", analytics.url() + "/hooks",
                "events", List.of("bookmark.*"), "description", "Analytics");
            var created = admin.post("/webhooks/endpoints", endpoint).json(Map.class);
            String secret = (String) created.get("secret");

            var ned = signedIn(client, "ned@mail.test");
            ned.post("/bookmarks", Map.of("url", "https://openjdk.org", "title", "JDK"));
            assertTrue(queues.awaitIdle(Duration.ofSeconds(10)));

            var delivery = analytics.lastRequest();
            String body = delivery.text();
            assertTrue(body.contains("\"type\":\"bookmark.saved\""), body);
            assertTrue(StandardWebhooks.verify(secret,
                delivery.header("webhook-id").orElseThrow(),
                Long.parseLong(delivery.header("webhook-timestamp").orElseThrow()),
                delivery.body(), delivery.header("webhook-signature").orElseThrow()));

            var id = ((Map<?, ?>) created.get("endpoint")).get("id");
            assertEquals(204, admin.delete("/webhooks/endpoints/" + id).status());
        }
    }
}
```

To test receiving, sign the request as the sender would. GitHub signs the body with HMAC-SHA256;
for Standard Webhooks senders, use `StandardWebhooks.sign(List.of(secret), id, timestamp, body)`.
Put a test secret in `application-test.yml`:

```java
package com.example.shelf.github;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.shelf.AppModule;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class GithubWebhooksTest {

    /** As in application-test.yml. */
    static final String SECRET = "test-only-github-webhook-secret";
    static final String BODY = """
        {"action":"published","release":{"name":"v1.0"},"repository":{"name":"shelf"}}""";

    /** Signs the body as GitHub does: X-Hub-Signature-256: sha256=<hex HMAC>. */
    static String signature(String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        byte[] key = SECRET.getBytes(StandardCharsets.UTF_8);
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        byte[] hmac = mac.doFinal(body.getBytes(StandardCharsets.UTF_8));
        return "sha256=" + HexFormat.of().formatHex(hmac);
    }

    @Test
    void aSignedReleaseIsAccepted(TestClient client) throws Exception {
        var github = client.withHeader("X-Hub-Signature-256", signature(BODY))
            .withHeader("X-GitHub-Delivery", "d-1");

        assertEquals(204, github.post("/webhooks/github", BODY).status());
        var again = github.post("/webhooks/github", BODY);
        assertEquals("{\"duplicate\":true}", again.body());
    }

    @Test
    void aWrongSignatureIsRefused(TestClient client) throws Exception {
        var forged = client.withHeader("X-Hub-Signature-256", signature("{}"))
            .withHeader("X-GitHub-Delivery", "d-2");

        assertEquals(401, forged.post("/webhooks/github", BODY).status());
    }
}
```

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| A library such as Svix's SDK, or your own `RestTemplate` calls | Svix's SDK, or a Bull queue you write | `webhooks.send(event, data)`, queued and signed |
| Your own table of endpoints | Your own table of endpoints | `marlin_webhooks`, and `WebhookEndpointsController` |
| A filter that checks `Stripe-Signature` | `rawBody: true` and the Stripe SDK | `@VerifyWebhook("stripe")` |
| Your own replay check | Your own replay check | Repeats answer `{"duplicate": true}` |

## When it fails

**A webhook route without `@Public`**:

```text
error: POST /webhooks/github (GithubWebhooksController.release) receives webhooks, and
  their senders don't sign in. Add @Public to the route or to GithubWebhooksController;
  @VerifyWebhook checks the signature, which proves the sender.
```

**A missing secret** stops the app as it starts:

```text
ConfigException: Config key 'marlin.webhooks.incoming.github.secret' uses
  ${GITHUB_WEBHOOK_SECRET}, which isn't set. Set GITHUB_WEBHOOK_SECRET in the environment
  or .env, or add a default: ${GITHUB_WEBHOOK_SECRET:value}.
```

**A name that isn't a scheme**, such as `@VerifyWebhook("gitlab")`, without a `scheme` setting:

```text
ConfigException: @VerifyWebhook("gitlab") needs marlin.webhooks.incoming.gitlab.scheme:
  one of standard, stripe, github, paystack or hmac. (It can be left out when the name is
  the scheme, such as @VerifyWebhook("stripe").)
```

**A wrong signature** answers 401, and the log names the setting to check, as above. The
sender sees only that the signature doesn't match.

## Related pages

- [Queues](queues.md): the `webhooks` queue that sends deliveries
- [Hashing and encryption](../security/hashing-and-encryption.md): the keys that encrypt
  endpoint secrets
- [Audit events](../security/audit-events.md): `webhook.rejected` and disabled endpoints
- [Configuration](../overview/configuration.md#secrets): keeping secrets out of the code
