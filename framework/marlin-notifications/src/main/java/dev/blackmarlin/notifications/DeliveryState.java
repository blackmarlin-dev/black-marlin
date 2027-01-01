package dev.blackmarlin.notifications;

/**
 * Where one delivery of a notification on one channel has got (ADR 0101, N6). Channels don't all
 * report everything: email and SMS don't say when they're read, so those stay {@link #SENT} or
 * {@link #DELIVERED}.
 */
public enum DeliveryState {
    /** Waiting: for its delay, a digest, or the end of quiet hours or a snooze. */
    QUEUED,
    /** The provider accepted it. */
    SENT,
    /** The provider, or the device, confirmed it arrived. */
    DELIVERED,
    /** The account saw it: opened in the inbox, or a push tapped. */
    READ,
    /** Its link was followed. */
    CLICKED,
    /** The provider refused it, or every retry failed. */
    FAILED,
    /** The address doesn't exist; the channel is skipped until the bounce is cleared. */
    BOUNCED,
    /** Not sent, with why: turned off, muted, withdrawn, read already, over the rate limit. */
    SKIPPED,
    /** Its time to live passed before it could be sent. */
    EXPIRED;

    /** How far it got, for a notification's own status: the furthest of its deliveries. */
    int rank() {
        return switch (this) {
            case SKIPPED, EXPIRED -> 0;
            case FAILED, BOUNCED -> 1;
            case QUEUED -> 2;
            case SENT -> 3;
            case DELIVERED -> 4;
            case READ -> 5;
            case CLICKED -> 6;
        };
    }
}
