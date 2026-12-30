package dev.blackmarlin.firebase;

import java.time.Duration;

/** What FCM answered for one message: sent, a token that's gone, or a failure. */
public sealed interface PushResult {

    /** Who the message went to, as the Dev UI shows it: a token's last characters, a topic or a condition. */
    String target();

    /** FCM took the message; {@code messageId} is its name, {@code projects/<id>/messages/<n>}. */
    record Sent(String target, String messageId) implements PushResult {
    }

    /** FCM says the token no longer reaches a device, such as after the app was uninstalled. It was deleted. */
    record Unregistered(String target) implements PushResult {
    }

    /**
     * FCM refused the message or couldn't take it.
     *
     * @param status     the HTTP status, or 0 when FCM couldn't be reached
     * @param code       FCM's error code, such as {@code QUOTA_EXCEEDED} or {@code INVALID_ARGUMENT}
     * @param retryAfter how long FCM asked to wait, or null
     */
    record Failed(String target, int status, String code, String message, Duration retryAfter) implements PushResult {

        /** Whether sending again later may work: FCM was busy or down. */
        public boolean retryable() {
            return status == 0 || status == 429 || status >= 500;
        }
    }
}
