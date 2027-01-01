package dev.blackmarlin.notifications;

/**
 * How often an account gets a type on a channel (ADR 0101, N3): at once, or gathered into a
 * digest that goes at the account's digest time, in its time zone.
 */
public enum Frequency {
    /** Each notification as it's sent. */
    INSTANT,
    /** Gathered, and sent at the top of each hour. */
    HOURLY,
    /** Gathered, and sent each day at the account's digest time (08:00 by default). */
    DAILY,
    /** Gathered, and sent each week on the account's digest day (Monday by default). */
    WEEKLY
}
