package dev.blackmarlin.webhooks;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.audit.Audit;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.http.IdempotencyStore;
import dev.blackmarlin.core.http.Interceptor;
import dev.blackmarlin.core.http.Invocation;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.function.Supplier;

/**
 * What {@link VerifyWebhook} adds to a route: checks the signature, then refuses repeats through
 * the app's idempotency store. Generated wiring creates it; the settings are read as the app
 * starts, so a missing secret stops it there.
 */
public final class VerifyWebhookInterceptor implements Interceptor {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.webhooks");

    private final IncomingWebhook webhook;
    private final Supplier<IdempotencyStore> store;
    private final Duration remember;
    private final Clock clock;

    /** For generated wiring: the settings under {@code marlin.webhooks.incoming.<name>}. */
    public VerifyWebhookInterceptor(MarlinApp app, String name) {
        this(IncomingWebhook.fromConfig(app.config(), name), app::idempotencyStore,
            app.config().getDuration("marlin.webhooks.incoming." + name + ".remember", Duration.ofDays(1)), Clock.systemUTC());
    }

    /**
     * @param webhook  the sender's settings
     * @param store    where handled deliveries are remembered
     * @param remember how long a delivery is remembered, to refuse repeats
     * @param clock    the time, to check timestamps
     */
    public VerifyWebhookInterceptor(IncomingWebhook webhook, Supplier<IdempotencyStore> store, Duration remember, Clock clock) {
        this.webhook = webhook;
        this.store = store;
        this.remember = remember;
        this.clock = clock;
    }

    @Override
    public Object intercept(Invocation invocation) throws Exception {
        var ctx = invocation.context();
        byte[] body = ctx.bodyBytes();
        IncomingWebhook.Verified verified;
        try {
            verified = webhook.verify(ctx, body, clock.instant());
        } catch (IncomingWebhook.Rejected e) {
            LOG.log(System.Logger.Level.WARNING, refusal(webhook.name(), e.getMessage()));
            Audit.denied("webhook.rejected", webhook.name(), Map.of("reason", e.getMessage()));
            throw HttpStatusException.unauthorized(e.getMessage());
        }
        String key = "webhook:" + webhook.name() + ":" + verified.replayKey();
        IdempotencyStore remembered = store.get();
        IdempotencyStore.Claim claim = remembered.claim(key, IncomingWebhook.fingerprint(body), remember);
        switch (claim) {
            case IdempotencyStore.Completed completed -> {
                ctx.status(200);
                return Map.of("duplicate", true);
            }
            case IdempotencyStore.InProgress inProgress ->
                throw HttpStatusException.conflict("This webhook is still being handled; send it again later.");
            case IdempotencyStore.Mismatch mismatch ->
                throw HttpStatusException.conflict("A different webhook was already received with this id.");
            case IdempotencyStore.Claimed claimed -> {
            }
        }
        try {
            Object result = invocation.proceed();
            remembered.complete(key, new IdempotencyStore.StoredResponse(200, Map.of(), new byte[0]), remember);
            return result;
        } catch (Exception | Error e) {
            remembered.release(key);
            throw e;
        }
    }

    /** The log line for a refused delivery; a wrong signature also names the setting to check, which the sender doesn't see. */
    static String refusal(String name, String reason) {
        return "Refused a " + name + " webhook: " + reason + (reason.equals(IncomingWebhook.MISMATCH)
            ? " If every delivery is refused, check that marlin.webhooks.incoming." + name + ".secret is the secret the sender"
                + " signs with." : "");
    }
}
