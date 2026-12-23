package dev.blackmarlin.core.client;

/**
 * Where a value about the caller came from (ADR 0059), so business rules can require values the
 * client can't make up.
 */
public enum Source {
    /** Seen by the server itself, such as the connection's IP address. */
    OBSERVED,
    /** Looked up by the server, such as an IP's network in a database file or the Tor exit list. */
    LOOKED_UP,
    /** Vouched for by the platform: Apple App Attest or Google Play Integrity. */
    ATTESTED,
    /** Sent by the client, which could send anything. */
    DECLARED
}
