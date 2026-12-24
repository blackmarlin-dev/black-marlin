package dev.blackmarlin.webhooks;

/** A delivery attempt that failed; the queue retries it after its backoff. */
public final class WebhookDeliveryException extends RuntimeException {

    public WebhookDeliveryException(String message) {
        super(message, null, false, false);
    }
}
