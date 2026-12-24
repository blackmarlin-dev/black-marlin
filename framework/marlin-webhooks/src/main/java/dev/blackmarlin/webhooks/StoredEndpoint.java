package dev.blackmarlin.webhooks;

import java.time.Instant;
import java.util.List;

/**
 * An endpoint as a {@link WebhookStore} keeps it, with its secrets. Stores that write it to disk
 * encrypt the secrets, as {@link DatabaseWebhookStore} does.
 *
 * @param id                  the endpoint's id
 * @param tenant              the tenant that added it, or empty without tenancy
 * @param url                 where deliveries are POSTed
 * @param events              the events it receives
 * @param description         the subscriber's note, or empty
 * @param secret              the signing secret, {@code whsec_...}
 * @param previousSecret      after a rotation, the old secret, or null
 * @param previousSecretUntil until when the old secret also signs, or null
 * @param enabled             whether deliveries are sent
 * @param disabledReason      why it was turned off, or null
 * @param failures            deliveries in a row that failed every attempt
 * @param createdAt           when it was added
 * @param updatedAt           when it last changed
 */
public record StoredEndpoint(String id, String tenant, String url, List<String> events, String description, String secret,
                             String previousSecret, Instant previousSecretUntil, boolean enabled, String disabledReason,
                             int failures, Instant createdAt, Instant updatedAt) {

    public StoredEndpoint {
        events = List.copyOf(events);
    }

    /** The endpoint without its secrets. */
    public WebhookEndpoint view() {
        return new WebhookEndpoint(id, url, events, description, enabled, disabledReason, failures, createdAt, updatedAt);
    }

    /** Whether it receives {@code event}: listed, matched by a {@code prefix.*}, or by {@code *}. */
    public boolean receives(String event) {
        for (String wanted : events) {
            if (wanted.equals("*") || wanted.equals(event)
                || wanted.endsWith(".*") && event.startsWith(wanted.substring(0, wanted.length() - 1))) {
                return true;
            }
        }
        return false;
    }

    /** The secrets that sign a delivery at {@code now}: the current one, and the old one during its overlap. */
    List<String> signingSecrets(Instant now) {
        if (previousSecret != null && previousSecretUntil != null && now.isBefore(previousSecretUntil)) {
            return List.of(secret, previousSecret);
        }
        return List.of(secret);
    }

    StoredEndpoint with(String url, List<String> events, String description, boolean enabled, String disabledReason, int failures,
                        Instant updatedAt) {
        return new StoredEndpoint(id, tenant, url, events, description, secret, previousSecret, previousSecretUntil, enabled,
            disabledReason, failures, createdAt, updatedAt);
    }

    StoredEndpoint withSecret(String secret, String previousSecret, Instant previousSecretUntil, Instant updatedAt) {
        return new StoredEndpoint(id, tenant, url, events, description, secret, previousSecret, previousSecretUntil, enabled,
            disabledReason, failures, createdAt, updatedAt);
    }

    @Override
    public String toString() {
        return "StoredEndpoint[id=" + id + ", tenant=" + tenant + ", url=" + url + ", events=" + events + ", enabled=" + enabled
            + ", secret=******]";
    }
}
