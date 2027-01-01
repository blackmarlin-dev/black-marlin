package dev.blackmarlin.notifications;

/**
 * Where a notification goes besides the account's inbox, which always keeps it (ADR 0101). More
 * channels come in later phases: SMS, WhatsApp, web push and the rest.
 */
public enum Channel {
    /** The inbox, live to the account's open apps. Always kept, so the inbox is the history. */
    IN_APP,
    /** The account's devices, through Firebase Cloud Messaging (ADR 0063). */
    PUSH,
    /** The account's email address, through marlin-mail (ADR 0023). */
    EMAIL
}
