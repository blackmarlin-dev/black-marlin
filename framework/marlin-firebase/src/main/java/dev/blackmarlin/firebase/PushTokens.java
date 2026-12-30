package dev.blackmarlin.firebase;

import java.time.Instant;
import java.util.List;

/**
 * The devices each account receives push messages on, by their FCM registration tokens.
 * {@link DatabasePushTokens} for apps, {@link InMemoryPushTokens} for tests.
 */
public interface PushTokens {

    /** One device's token. {@code platform} is what the client said, such as {@code android}, {@code ios} or {@code web}. */
    record PushToken(String token, String accountId, String platform, Instant createdAt) {
    }

    /** Keeps the token for the account. A token another account had moves to this one: the device changed hands. */
    void register(String accountId, String token, String platform, Instant now);

    /** Removes the account's token; false when the account had no such token. */
    boolean remove(String accountId, String token);

    /** Removes a token whoever has it, as when FCM says it's unregistered. */
    void remove(String token);

    /** The account's tokens, newest first. */
    List<PushToken> forAccount(String accountId);
}
