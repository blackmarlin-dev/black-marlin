package dev.blackmarlin.webhooks;

import java.time.Instant;
import java.util.List;

/**
 * An endpoint a subscriber added to receive webhooks, as the app shows it: never with its secret,
 * which {@link Webhooks#create} and {@link Webhooks#rotateSecret} return once.
 *
 * @param id             the endpoint's id
 * @param url            where deliveries are POSTed
 * @param events         the events it receives: names such as {@code order.paid}, {@code order.*}
 *                       for every order event, or {@code *} for all
 * @param description    the subscriber's note, or empty
 * @param enabled        whether deliveries are sent
 * @param disabledReason why it was turned off, such as repeated failures; null while enabled
 * @param failures       deliveries in a row that failed every attempt
 * @param createdAt      when it was added
 * @param updatedAt      when it last changed
 */
public record WebhookEndpoint(String id, String url, List<String> events, String description, boolean enabled,
                              String disabledReason, int failures, Instant createdAt, Instant updatedAt) {

    public WebhookEndpoint {
        events = List.copyOf(events);
    }

    /**
     * A new endpoint, as a request body.
     *
     * @param url         where deliveries go: https, or http in dev and test
     * @param events      the events it receives
     * @param description a note for the subscriber, or null
     */
    public record New(String url, List<String> events, String description) {
    }

    /**
     * Changes to an endpoint, as a request body; null leaves a value as it is.
     *
     * @param url         a new address
     * @param events      the events it receives instead
     * @param description a new note
     * @param enabled     false turns it off, true turns it back on and clears its failures
     */
    public record Change(String url, List<String> events, String description, Boolean enabled) {
    }

    /**
     * An endpoint with its signing secret, returned once when it's added or its secret rotated.
     * Subscribers verify deliveries with the secret, as the Standard Webhooks libraries do.
     *
     * @param endpoint the endpoint
     * @param secret   {@code whsec_} and the key in base64
     */
    public record WithSecret(WebhookEndpoint endpoint, String secret) {

        @Override
        public String toString() {
            return "WithSecret[endpoint=" + endpoint + ", secret=******]";
        }
    }
}
