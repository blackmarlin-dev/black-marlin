package dev.blackmarlin.oauth2;

import java.time.Instant;
import java.util.Objects;

/**
 * An account's identity at a provider: who the provider says the user is ({@code subject}), and
 * the account that identity signs in to.
 *
 * @param email the verified email the provider gave when it was linked, for showing; may be null
 */
public record ExternalIdentity(String provider, String subject, String accountId, String email, Instant linkedAt) {

    public ExternalIdentity {
        Objects.requireNonNull(provider, "provider");
        Objects.requireNonNull(subject, "subject");
        Objects.requireNonNull(accountId, "accountId");
        Objects.requireNonNull(linkedAt, "linkedAt");
    }
}
