package dev.blackmarlin.webhooks;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Where {@link Webhooks} keeps endpoints and deliveries: {@link DatabaseWebhookStore} in an app's
 * database, or {@link InMemoryWebhookStore} for tests.
 */
public interface WebhookStore {

    void addEndpoint(StoredEndpoint endpoint);

    /** Any tenant's endpoint, for the worker sending to it. */
    Optional<StoredEndpoint> endpoint(String id);

    /** The tenant's endpoints, oldest first. */
    List<StoredEndpoint> endpoints(String tenant);

    /** Every tenant's endpoints, newest first, for the Dev UI. */
    List<StoredEndpoint> recentEndpoints(int limit);

    void updateEndpoint(StoredEndpoint endpoint);

    /** Deletes an endpoint and its deliveries; false when it doesn't exist. */
    boolean deleteEndpoint(String id);

    /**
     * Counts a delivery that failed every attempt.
     *
     * @return the endpoint's failures in a row, after this one
     */
    int failed(String endpointId);

    /** Sets an endpoint's failures in a row back to 0 after a success. */
    void succeeded(String endpointId);

    void addDelivery(WebhookDelivery delivery);

    Optional<WebhookDelivery> delivery(String id);

    void updateDelivery(WebhookDelivery delivery);

    /** An endpoint's deliveries, newest first. */
    List<WebhookDelivery> deliveries(String endpointId, int limit);

    /** Every endpoint's deliveries, newest first, for the Dev UI. */
    List<WebhookDelivery> recentDeliveries(int limit);

    /** Deletes deliveries made before {@code cutoff}; returns how many. */
    int deleteDeliveriesBefore(Instant cutoff);
}
