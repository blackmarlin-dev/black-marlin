package dev.blackmarlin.aws;

import java.time.Instant;
import java.util.Objects;

/**
 * AWS credentials. {@link #toString()} never shows the secret key or the session token.
 *
 * @param accessKey    the access key id
 * @param secretKey    the secret access key
 * @param sessionToken the session token of temporary credentials, or {@code null}
 * @param expiration   when temporary credentials expire, or {@code null} for long-lived keys
 */
public record AwsCredentials(String accessKey, String secretKey, String sessionToken, Instant expiration) {

    /** Checks the keys are there; a blank session token means none. */
    public AwsCredentials {
        Objects.requireNonNull(accessKey, "accessKey");
        Objects.requireNonNull(secretKey, "secretKey");
        sessionToken = sessionToken == null || sessionToken.isBlank() ? null : sessionToken;
    }

    @Override
    public String toString() {
        return "AwsCredentials[accessKey=" + accessKey + ", secretKey=******"
            + (sessionToken == null ? "" : ", sessionToken=******") + (expiration == null ? "" : ", expiration=" + expiration) + "]";
    }
}
