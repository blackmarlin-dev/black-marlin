package dev.blackmarlin.webhooks;

import java.time.Instant;

/**
 * One event sent to one endpoint, with how its last attempt went.
 *
 * @param id             the delivery's id, sent as the {@code webhook-id} header
 * @param endpointId     the endpoint it goes to
 * @param tenant         the endpoint's tenant, or empty without tenancy
 * @param event          the event's name, such as {@code order.paid}
 * @param payload        the JSON body sent: {@code {"type": ..., "timestamp": ..., "data": ...}}
 * @param status         pending until it succeeds or runs out of attempts
 * @param attempts       how many times it was sent
 * @param responseStatus the last attempt's response status, or null
 * @param responseBody   the start of the last response's body, or null
 * @param error          why the last attempt failed, or null
 * @param createdAt      when the event was sent
 * @param lastAttemptAt  when it was last sent, or null
 */
public record WebhookDelivery(String id, String endpointId, String tenant, String event, String payload, Status status, int attempts,
                              Integer responseStatus, String responseBody, String error, Instant createdAt, Instant lastAttemptAt) {

    /** Where a delivery stands. */
    public enum Status {
        /** Waiting for its first attempt, or for a retry. */
        PENDING,
        /** The endpoint answered 2xx. */
        SUCCEEDED,
        /** Every attempt failed, or the endpoint was turned off or deleted. */
        FAILED
    }

    /** This delivery after an attempt. */
    WebhookDelivery attempted(Status status, Integer responseStatus, String responseBody, String error, Instant at) {
        return new WebhookDelivery(id, endpointId, tenant, event, payload, status, attempts + 1, responseStatus, responseBody, error,
            createdAt, at);
    }

    /** This delivery, closed without another attempt. */
    WebhookDelivery closed(Status status, String error) {
        return new WebhookDelivery(id, endpointId, tenant, event, payload, status, attempts, responseStatus, responseBody, error,
            createdAt, lastAttemptAt);
    }
}
