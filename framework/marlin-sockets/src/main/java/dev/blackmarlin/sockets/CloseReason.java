package dev.blackmarlin.sockets;

/**
 * Why a connection closed: the WebSocket close code and its reason. Codes Marlin uses:
 * 1000 normal, 1001 the server is shutting down, 1003 a kind of message the socket doesn't take,
 * 1006 the connection dropped without a close, 1008 too many messages, 1009 a message too large,
 * 1011 a failure in {@code @OnOpen}, 1013 a client too slow to read what's sent, and 4000 plus an
 * HTTP status for a refusal after the connection opened, such as 4401 when the caller's token
 * expires.
 *
 * @param code   the close code
 * @param reason the reason, possibly empty
 */
public record CloseReason(int code, String reason) {

    public static final int NORMAL = 1000;
    public static final int GOING_AWAY = 1001;
    public static final int UNSUPPORTED = 1003;
    public static final int DROPPED = 1006;
    public static final int POLICY = 1008;
    public static final int TOO_LARGE = 1009;
    public static final int FAILED = 1011;
    public static final int TOO_SLOW = 1013;
    public static final int TOKEN_EXPIRED = 4401;

    public CloseReason {
        reason = reason == null ? "" : reason;
    }

    /** Whether the connection ended cleanly: closed normally or because the server went away. */
    public boolean normal() {
        return code == NORMAL || code == GOING_AWAY;
    }
}
