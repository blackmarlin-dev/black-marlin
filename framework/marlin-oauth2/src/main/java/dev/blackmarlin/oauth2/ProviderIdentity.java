package dev.blackmarlin.oauth2;

import java.util.Map;

/**
 * Who a provider says signed in, after its answer was checked.
 *
 * @param subject       the provider's id for the user, which never changes: the ID token's
 *                      {@code sub}, or GitHub's numeric id
 * @param verifiedEmail an email the provider says the user owns, or null when it gave none
 *                      marked verified; unverified emails are never passed on
 * @param name          the user's display name, or null
 * @param claims        the ID token's claims, or GitHub's user object
 */
public record ProviderIdentity(String provider, String subject, String verifiedEmail, String name, Map<String, Object> claims) {

    @Override
    public String toString() {
        return "ProviderIdentity[provider=" + provider + ", subject=" + subject + "]";
    }
}
