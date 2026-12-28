package dev.blackmarlin.webhooks;

import dev.blackmarlin.core.audit.Audit;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.core.tracing.TraceContext;
import dev.blackmarlin.queue.PermanentFailure;
import dev.blackmarlin.queue.Queue;
import dev.blackmarlin.queue.QueueJob;
import dev.blackmarlin.queue.Queues;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Webhooks the app sends to its subscribers (ADR 0060). Subscribers add endpoints, usually through
 * the app's {@code WebhookEndpointsController}; the app sends events, and every endpoint that
 * receives the event gets a signed delivery:
 *
 * <pre>{@code
 * webhooks.send("order.paid", new OrderPaid(order.id(), order.total()));
 * }</pre>
 *
 * <p>Each delivery is a POST of {@code {"type": "order.paid", "timestamp": ..., "data": {...}}}
 * with the <a href="https://www.standardwebhooks.com">Standard Webhooks</a> headers
 * ({@code webhook-id}, {@code webhook-timestamp}, {@code webhook-signature}), so subscribers can
 * verify it with any Standard Webhooks library. Deliveries go through the {@code webhooks} queue:
 * sent inside a transaction, they wait for its commit. A response other than 2xx is retried with
 * backoff; a delivery that fails every attempt counts against its endpoint, which is turned off
 * after {@code marlin.webhooks.disable-after} of them in a row, or at once when it answers 410
 * Gone.
 *
 * <p>With tenancy, give the builder the current tenant: each tenant sees and receives only its
 * own endpoints' deliveries.
 */
public final class Webhooks {

    /** The queue deliveries go through. */
    public static final String QUEUE = "webhooks";

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.webhooks");
    private static final Pattern EVENT = Pattern.compile("[a-z0-9][a-z0-9_.-]{0,199}");
    private static final int BODY_KEPT = 1000;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final WebhookStore store;
    private final Queue<WebhookJob> queue;
    private final Supplier<String> tenant;
    private final Clock clock;
    private final HttpClient http;
    private final Duration timeout;
    private final int attempts;
    private final String backoff;
    private final int disableAfter;
    private final Duration retention;
    private final Duration rotationOverlap;
    private final boolean requireHttps;
    private final boolean allowPrivate;
    private volatile Instant pruned = Instant.EPOCH;

    private Webhooks(Builder b) {
        this.store = b.store;
        this.tenant = b.tenant;
        this.clock = b.clock;
        this.timeout = b.timeout;
        this.attempts = b.attempts;
        this.backoff = b.backoff;
        this.disableAfter = b.disableAfter;
        this.retention = b.retention;
        this.rotationOverlap = b.rotationOverlap;
        this.requireHttps = b.requireHttps;
        this.allowPrivate = b.allowPrivate;
        this.http = b.http != null ? b.http
            : HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER).build();
        this.queue = b.queues.of(QUEUE, WebhookJob.class);
        try {
            queue.job(new WebhookJob("check")).backoff(backoff); // checked here, not on the first send
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("marlin.webhooks.backoff: " + e.getMessage(), e);
        }
        b.queues.worker(QUEUE, WebhookJob.class, this::deliver, "marlin-webhooks (Webhooks)", b.concurrency);
    }

    /**
     * Starts webhooks kept in {@code store}, delivered through {@code queues}:
     * <pre>{@code
     * Webhooks.builder(new DatabaseWebhookStore(db), queues).fromConfig(config).build();
     * }</pre>
     */
    public static Builder builder(WebhookStore store, Queues queues) {
        return new Builder(store, queues);
    }

    // ---------------------------------------------------------------- sending

    /**
     * Sends an event to every enabled endpoint of the current tenant that receives it. In a
     * transaction, nothing is sent unless it commits.
     *
     * @param event the event's name, such as {@code order.paid}: lower-case letters, digits, '.',
     *              '_' and '-'
     * @param data  the event's data, written as JSON under {@code data}
     * @return the deliveries' ids, one per endpoint; empty when no endpoint receives the event
     */
    public List<String> send(String event, Object data) {
        if (event == null || !EVENT.matcher(event).matches()) {
            throw new IllegalArgumentException("\"" + event + "\" isn't an event name. Use lower-case letters, digits, '.', '_'"
                + " and '-', such as order.paid.");
        }
        prune();
        String owner = tenant.get();
        List<StoredEndpoint> receiving = store.endpoints(owner).stream().filter(StoredEndpoint::enabled).filter(e -> e.receives(event))
            .toList();
        if (receiving.isEmpty()) {
            return List.of();
        }
        Instant now = clock.instant();
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("type", event);
        envelope.put("timestamp", now.toString());
        envelope.put("data", data);
        String payload = Json.writeOutgoing(envelope);
        List<String> ids = new ArrayList<>();
        for (StoredEndpoint endpoint : receiving) {
            String id = "msg_" + HexFormat.of().formatHex(random(16));
            store.addDelivery(new WebhookDelivery(id, endpoint.id(), owner, event, payload, WebhookDelivery.Status.PENDING, 0, null, null,
                null, now, null));
            queue.job(new WebhookJob(id)).id(id).attempts(attempts).backoff(backoff).add();
            ids.add(id);
        }
        return ids;
    }

    /** Runs one attempt of a delivery: the {@code webhooks} queue's worker. */
    void deliver(WebhookJob job, QueueJob attempt) throws Exception {
        Optional<WebhookDelivery> found = store.delivery(job.deliveryId());
        if (found.isEmpty()) {
            return; // deleted with its endpoint, or pruned
        }
        WebhookDelivery delivery = found.get();
        if (delivery.status() != WebhookDelivery.Status.PENDING) {
            return;
        }
        Optional<StoredEndpoint> target = store.endpoint(delivery.endpointId());
        if (target.isEmpty() || !target.get().enabled()) {
            store.updateDelivery(delivery.closed(WebhookDelivery.Status.FAILED,
                target.isEmpty() ? "The endpoint was deleted." : "The endpoint is turned off: " + target.get().disabledReason()));
            return;
        }
        StoredEndpoint endpoint = target.get();
        String problem = Addresses.problem(endpoint.url(), requireHttps, allowPrivate, true);
        if (problem != null) {
            store.updateDelivery(delivery.attempted(WebhookDelivery.Status.FAILED, null, null, problem, clock.instant()));
            failedForGood(endpoint);
            throw new PermanentFailure(problem);
        }

        Instant now = clock.instant();
        byte[] body = delivery.payload().getBytes(StandardCharsets.UTF_8);
        long timestamp = now.getEpochSecond();
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(endpoint.url()))
            .timeout(timeout)
            .header("Content-Type", "application/json")
            .header("User-Agent", "Marlin-Webhooks")
            .header(StandardWebhooks.ID, delivery.id())
            .header(StandardWebhooks.TIMESTAMP, Long.toString(timestamp))
            .header(StandardWebhooks.SIGNATURE, StandardWebhooks.sign(endpoint.signingSecrets(now), delivery.id(), timestamp, body));
        // The worker runs in the trace the event was sent in (ADR 0076), so a subscriber can join it.
        TraceContext.current().ifPresent(trace -> {
            builder.header(TraceContext.TRACEPARENT, trace.traceparent());
            if (trace.traceState() != null) {
                builder.header(TraceContext.TRACESTATE, trace.traceState());
            }
        });
        HttpRequest request = builder.POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();

        Integer status = null;
        String responseBody = null;
        String error;
        try {
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            status = response.statusCode();
            try (InputStream in = response.body()) {
                responseBody = new String(in.readNBytes(BODY_KEPT), StandardCharsets.UTF_8);
            } catch (IOException e) {
                responseBody = null;
            }
            if (status >= 200 && status < 300) {
                store.updateDelivery(delivery.attempted(WebhookDelivery.Status.SUCCEEDED, status, responseBody, null, clock.instant()));
                store.succeeded(endpoint.id());
                return;
            }
            error = status >= 300 && status < 400
                ? "The endpoint answered " + status + " (a redirect); webhooks don't follow redirects, so set the endpoint to the"
                    + " final URL."
                : "The endpoint answered " + status + ".";
        } catch (HttpTimeoutException e) {
            error = "The endpoint didn't answer within " + timeout.toSeconds() + "s (marlin.webhooks.timeout).";
        } catch (IOException e) {
            error = "The endpoint couldn't be reached: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }

        if (status != null && status == 410) {
            store.updateDelivery(delivery.attempted(WebhookDelivery.Status.FAILED, status, responseBody, error, clock.instant()));
            disable(endpoint, "The endpoint answered 410 Gone.");
            throw new PermanentFailure(error + " It was turned off.");
        }
        boolean last = attempt.lastAttempt();
        store.updateDelivery(delivery.attempted(last ? WebhookDelivery.Status.FAILED : WebhookDelivery.Status.PENDING, status,
            responseBody, error, clock.instant()));
        if (last) {
            failedForGood(endpoint);
        }
        throw new WebhookDeliveryException(error);
    }

    private void failedForGood(StoredEndpoint endpoint) {
        int failures = store.failed(endpoint.id());
        if (failures >= disableAfter) {
            disable(endpoint, failures + " deliveries in a row failed every attempt.");
        }
    }

    private void disable(StoredEndpoint endpoint, String reason) {
        store.endpoint(endpoint.id()).filter(StoredEndpoint::enabled).ifPresent(current -> {
            store.updateEndpoint(current.with(current.url(), current.events(), current.description(), false, reason, current.failures(),
                clock.instant()));
            LOG.log(System.Logger.Level.WARNING, "Webhook endpoint " + endpoint.id() + " (" + endpoint.url() + ") was turned off: "
                + reason);
            Audit.failure("webhook.endpoint.disabled", endpoint.id(), Map.of("reason", reason));
        });
    }

    private void prune() {
        Instant now = clock.instant();
        if (pruned.plus(Duration.ofDays(1)).isAfter(now)) {
            return;
        }
        pruned = now;
        try {
            store.deleteDeliveriesBefore(now.minus(retention));
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "Old webhook deliveries couldn't be deleted; trying again tomorrow.", e);
        }
    }

    // ---------------------------------------------------------------- endpoints

    /**
     * Adds an endpoint for the current tenant, with a new secret.
     *
     * @return the endpoint and its secret, the only time the secret is shown
     * @throws HttpStatusException 400 when the URL or events can't be used
     */
    public WebhookEndpoint.WithSecret create(WebhookEndpoint.New endpoint) {
        if (endpoint == null) {
            throw HttpStatusException.badRequest("Send the endpoint: {\"url\": \"https://...\", \"events\": [\"order.paid\"]}.");
        }
        String url = url(endpoint.url());
        List<String> events = events(endpoint.events());
        Instant now = clock.instant();
        String secret = StandardWebhooks.newSecret();
        StoredEndpoint stored = new StoredEndpoint(UUID.randomUUID().toString(), tenant.get(), url, events,
            description(endpoint.description()), secret, null, null, true, null, 0, now, now);
        store.addEndpoint(stored);
        Audit.success("webhook.endpoint.created", stored.id(), Map.of("url", url, "events", String.join(",", events)));
        return new WebhookEndpoint.WithSecret(stored.view(), secret);
    }

    /** The current tenant's endpoints, oldest first. */
    public List<WebhookEndpoint> endpoints() {
        return store.endpoints(tenant.get()).stream().map(StoredEndpoint::view).toList();
    }

    /** One of the current tenant's endpoints. */
    public Optional<WebhookEndpoint> endpoint(String id) {
        return own(id).map(StoredEndpoint::view);
    }

    /**
     * Changes one of the current tenant's endpoints. Turning it back on clears its failures.
     *
     * @throws HttpStatusException 404 when the tenant has no such endpoint, 400 for a bad value
     */
    public WebhookEndpoint update(String id, WebhookEndpoint.Change change) {
        StoredEndpoint current = require(id);
        if (change == null) {
            return current.view();
        }
        String url = change.url() == null ? current.url() : url(change.url());
        List<String> events = change.events() == null ? current.events() : events(change.events());
        String description = change.description() == null ? current.description() : description(change.description());
        boolean enabled = change.enabled() == null ? current.enabled() : change.enabled();
        boolean reenabled = enabled && !current.enabled();
        StoredEndpoint updated = current.with(url, events, description, enabled,
            enabled ? null : current.enabled() ? "Turned off by the subscriber." : current.disabledReason(),
            reenabled ? 0 : current.failures(), clock.instant());
        store.updateEndpoint(updated);
        Audit.success("webhook.endpoint.updated", id, Map.of("url", url, "events", String.join(",", events), "enabled", enabled));
        return updated.view();
    }

    /**
     * Deletes one of the current tenant's endpoints and its deliveries.
     *
     * @return false when the tenant has no such endpoint
     */
    public boolean delete(String id) {
        if (own(id).isEmpty()) {
            return false;
        }
        boolean deleted = store.deleteEndpoint(id);
        if (deleted) {
            Audit.success("webhook.endpoint.deleted", id, Map.of());
        }
        return deleted;
    }

    /**
     * Gives an endpoint a new secret. The old one keeps signing alongside it for
     * {@code marlin.webhooks.rotation-overlap} (a day by default), so the subscriber can switch
     * without missing deliveries.
     *
     * @return the endpoint and its new secret, the only time it's shown
     * @throws HttpStatusException 404 when the tenant has no such endpoint
     */
    public WebhookEndpoint.WithSecret rotateSecret(String id) {
        StoredEndpoint current = require(id);
        Instant now = clock.instant();
        String secret = StandardWebhooks.newSecret();
        StoredEndpoint rotated = current.withSecret(secret, current.secret(), now.plus(rotationOverlap), now);
        store.updateEndpoint(rotated);
        Audit.success("webhook.endpoint.secret_rotated", id, Map.of());
        return new WebhookEndpoint.WithSecret(rotated.view(), secret);
    }

    /**
     * One of the current tenant's endpoints' deliveries, newest first.
     *
     * @throws HttpStatusException 404 when the tenant has no such endpoint
     */
    public List<WebhookDelivery> deliveries(String endpointId, int limit) {
        require(endpointId);
        return store.deliveries(endpointId, Math.clamp(limit, 1, 500));
    }

    /**
     * Sends a delivery again, with the same {@code webhook-id}, after it failed or to replay it.
     *
     * @return the delivery, pending again
     * @throws HttpStatusException 404 when the tenant has no such delivery, 409 while it's still
     *                             being sent or its endpoint is turned off
     */
    public WebhookDelivery redeliver(String deliveryId) {
        String owner = tenant.get();
        WebhookDelivery delivery = store.delivery(deliveryId).filter(d -> d.tenant().equals(owner))
            .orElseThrow(() -> HttpStatusException.notFound("There's no webhook delivery " + deliveryId + "."));
        if (delivery.status() == WebhookDelivery.Status.PENDING) {
            throw HttpStatusException.conflict("Delivery " + deliveryId + " is still being sent. Redeliver it once it has succeeded or"
                + " failed.");
        }
        StoredEndpoint endpoint = require(delivery.endpointId());
        if (!endpoint.enabled()) {
            throw HttpStatusException.conflict("Endpoint " + endpoint.id() + " is turned off (" + endpoint.disabledReason() + ")."
                + " Turn it on with {\"enabled\": true}, then redeliver.");
        }
        WebhookDelivery pending = delivery.closed(WebhookDelivery.Status.PENDING, null);
        store.updateDelivery(pending);
        queue.job(new WebhookJob(deliveryId)).id(deliveryId + ":" + delivery.attempts()).attempts(attempts).backoff(backoff).add();
        return pending;
    }

    /** What the Dev UI's Webhooks section shows: every tenant's latest endpoints and deliveries, never a secret. */
    Map<String, Object> devStatus(int limit) {
        Map<String, String> urls = new java.util.HashMap<>();
        List<Map<String, Object>> endpoints = new ArrayList<>();
        for (StoredEndpoint e : store.recentEndpoints(limit)) {
            urls.put(e.id(), e.url());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", e.id());
            m.put("tenant", e.tenant());
            m.put("url", e.url());
            m.put("events", e.events());
            m.put("description", e.description());
            m.put("enabled", e.enabled());
            m.put("disabledReason", e.disabledReason());
            m.put("failures", e.failures());
            m.put("createdAt", e.createdAt().toString());
            endpoints.add(m);
        }
        List<Map<String, Object>> deliveries = new ArrayList<>();
        for (WebhookDelivery d : store.recentDeliveries(limit)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", d.id());
            m.put("endpointId", d.endpointId());
            m.put("url", urls.computeIfAbsent(d.endpointId(), id -> store.endpoint(id).map(StoredEndpoint::url).orElse(null)));
            m.put("event", d.event());
            m.put("status", d.status().name());
            m.put("attempts", d.attempts());
            m.put("responseStatus", d.responseStatus());
            m.put("error", d.error());
            m.put("createdAt", d.createdAt().toString());
            m.put("lastAttemptAt", d.lastAttemptAt() == null ? null : d.lastAttemptAt().toString());
            deliveries.add(m);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("attempts", attempts);
        body.put("backoff", backoff);
        body.put("timeout", timeout.toString());
        body.put("disableAfter", disableAfter);
        body.put("retention", retention.toString());
        body.put("endpoints", endpoints);
        body.put("deliveries", deliveries);
        return body;
    }

    /** The store, for the Dev UI and tests. */
    public WebhookStore store() {
        return store;
    }

    private Optional<StoredEndpoint> own(String id) {
        String owner = tenant.get();
        return id == null ? Optional.empty() : store.endpoint(id).filter(e -> e.tenant().equals(owner));
    }

    private StoredEndpoint require(String id) {
        return own(id).orElseThrow(() -> HttpStatusException.notFound("There's no webhook endpoint " + id + "."));
    }

    private String url(String url) {
        if (url == null || url.isBlank()) {
            throw HttpStatusException.badRequest("A webhook endpoint needs a url, such as https://example.com/webhooks.");
        }
        String trimmed = url.strip();
        if (trimmed.length() > 2000) {
            throw HttpStatusException.badRequest("A webhook endpoint's url is at most 2000 characters.");
        }
        String problem = Addresses.problem(trimmed, requireHttps, allowPrivate, true);
        if (problem != null) {
            throw HttpStatusException.badRequest(problem);
        }
        return trimmed;
    }

    private static List<String> events(List<String> events) {
        if (events == null || events.isEmpty()) {
            throw HttpStatusException.badRequest("Name the events the endpoint receives, such as [\"order.paid\"], [\"order.*\"] or"
                + " [\"*\"] for all.");
        }
        List<String> out = new ArrayList<>();
        for (String event : events) {
            String e = event == null ? "" : event.strip();
            String name = e.endsWith(".*") ? e.substring(0, e.length() - 2) : e;
            if (!e.equals("*") && !EVENT.matcher(name).matches()) {
                throw HttpStatusException.badRequest("\"" + event + "\" isn't an event. Use a name such as order.paid, order.* for every"
                    + " order event, or * for all.");
            }
            if (!out.contains(e)) {
                out.add(e);
            }
        }
        if (String.join(",", out).length() > 2000) {
            throw HttpStatusException.badRequest("That's too many events for one endpoint; use a wildcard such as order.*.");
        }
        return out;
    }

    private static String description(String description) {
        String d = description == null ? "" : description.strip();
        if (d.length() > 500) {
            throw HttpStatusException.badRequest("A webhook endpoint's description is at most 500 characters.");
        }
        return d;
    }

    private static byte[] random(int n) {
        byte[] bytes = new byte[n];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    /** Settings for {@link Webhooks}; read them with {@link #fromConfig}. */
    public static final class Builder {

        private final WebhookStore store;
        private final Queues queues;
        private Supplier<String> tenant = () -> "";
        private Clock clock = Clock.systemUTC();
        private HttpClient http;
        private Duration timeout = Duration.ofSeconds(10);
        private int attempts = 8;
        private String backoff = "exponential 30s";
        private int concurrency = 4;
        private int disableAfter = 5;
        private Duration retention = Duration.ofDays(30);
        private Duration rotationOverlap = Duration.ofDays(1);
        private boolean requireHttps = true;
        private boolean allowPrivate;

        private Builder(WebhookStore store, Queues queues) {
            if (store == null || queues == null) {
                throw new IllegalArgumentException("Webhooks need a store and the app's Queues: Webhooks.builder(new"
                    + " DatabaseWebhookStore(db), queues).");
            }
            this.store = store;
            this.queues = queues;
        }

        /**
         * Reads {@code marlin.webhooks.*}: {@code attempts}, {@code backoff}, {@code concurrency},
         * {@code timeout}, {@code disable-after}, {@code retention}, {@code rotation-overlap},
         * {@code require-https} and {@code allow-private-addresses}. In the dev and test profiles,
         * endpoints may be plain http and on private addresses unless those say otherwise.
         */
        public Builder fromConfig(Config config) {
            boolean local = config.hasProfile("dev") || config.hasProfile("test");
            attempts = config.getInt("marlin.webhooks.attempts", attempts);
            backoff = config.getString("marlin.webhooks.backoff", backoff);
            concurrency = config.getInt("marlin.webhooks.concurrency", concurrency);
            timeout = config.getDuration("marlin.webhooks.timeout", timeout);
            disableAfter = config.getInt("marlin.webhooks.disable-after", disableAfter);
            retention = config.getDuration("marlin.webhooks.retention", retention);
            rotationOverlap = config.getDuration("marlin.webhooks.rotation-overlap", rotationOverlap);
            requireHttps = config.getBoolean("marlin.webhooks.require-https", !local);
            allowPrivate = config.getBoolean("marlin.webhooks.allow-private-addresses", local);
            return this;
        }

        /** The current tenant, such as {@code tenants::current}; without it every endpoint is the app's. */
        public Builder tenant(Supplier<String> tenant) {
            this.tenant = tenant;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = clock;
            return this;
        }

        /** The HTTP client deliveries are sent with; by default one that doesn't follow redirects. */
        public Builder http(HttpClient http) {
            this.http = http;
            return this;
        }

        /** How many times a delivery is sent before it fails for good; default 8. */
        public Builder attempts(int attempts) {
            this.attempts = attempts;
            return this;
        }

        /** The wait between attempts, as for queue jobs; default {@code exponential 30s}. */
        public Builder backoff(String backoff) {
            this.backoff = backoff;
            return this;
        }

        /** Whether plain http and private addresses are refused; both are allowed in dev and test. */
        public Builder addresses(boolean requireHttps, boolean allowPrivate) {
            this.requireHttps = requireHttps;
            this.allowPrivate = allowPrivate;
            return this;
        }

        public Webhooks build() {
            if (attempts < 1) {
                throw new IllegalStateException("marlin.webhooks.attempts is " + attempts + "; use 1 or more, such as 8.");
            }
            if (disableAfter < 1) {
                throw new IllegalStateException("marlin.webhooks.disable-after is " + disableAfter + "; use 1 or more, such as 5.");
            }
            if (concurrency < 1) {
                throw new IllegalStateException("marlin.webhooks.concurrency is " + concurrency + "; use 1 or more, such as 4.");
            }
            if (timeout.isNegative() || timeout.isZero()) {
                throw new IllegalStateException("marlin.webhooks.timeout must be positive, such as PT10S.");
            }
            return new Webhooks(this);
        }
    }
}
