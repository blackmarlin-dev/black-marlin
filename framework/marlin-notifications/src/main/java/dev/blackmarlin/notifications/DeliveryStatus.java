package dev.blackmarlin.notifications;

import java.time.Instant;

/**
 * How far a notification got on one channel (ADR 0101, N6).
 *
 * @param channel     the channel
 * @param status      where it's got
 * @param reason      why it was skipped, held or failed, or which digest it went in; or null
 * @param updatedAt   when the status last changed
 * @param sentAt      when the provider accepted it, or null
 * @param deliveredAt when it arrived, where the channel says, or null
 * @param readAt      when the account saw it, where the channel says, or null
 */
public record DeliveryStatus(Channel channel, DeliveryState status, String reason, Instant updatedAt, Instant sentAt,
                             Instant deliveredAt, Instant readAt) {
}
