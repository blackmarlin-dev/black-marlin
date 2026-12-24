package dev.blackmarlin.webhooks;

/**
 * A job of the {@code webhooks} queue: one delivery to attempt. Public only so the queue can store
 * it as JSON.
 *
 * @param deliveryId the delivery's id
 */
public record WebhookJob(String deliveryId) {
}
