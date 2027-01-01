package dev.blackmarlin.notifications;

/**
 * How far a notification got on one channel (ADR 0101, N6).
 *
 * @param channel the channel
 * @param status  QUEUED, SENT, DELIVERED, READ, FAILED or SKIPPED
 * @param reason  why it was skipped, held or failed, or null
 */
public record DeliveryStatus(Channel channel, String status, String reason) {
}
