package dev.blackmarlin.core.config;

import com.fasterxml.jackson.annotation.JsonValue;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Objects;

/**
 * A config value that must not be shown: a password, an API key, a signing key. Use it as a
 * {@code @Config} record component:
 *
 * <pre>{@code
 * @Config("payments")
 * public record PaymentsConfig(URI gatewayUrl, Secret apiKey) {}
 *
 * client.header("Authorization", "Bearer " + config.apiKey().reveal());
 * }</pre>
 *
 * <p>{@code toString()}, its JSON form, {@code marlin config}, the Dev UI and config error messages
 * show {@code ******}. {@link #reveal()} returns the value; call it where the value is used, not
 * earlier, so it isn't kept in a field that something logs. A key read as a {@code Secret} is
 * masked everywhere, whatever its name.
 */
public final class Secret {

    private static final String MASK = "******";

    private final String value;

    private Secret(String value) {
        this.value = value;
    }

    /**
     * Wraps a value, for tests and code that builds config records by hand.
     *
     * @param value the secret value
     * @return the secret
     */
    public static Secret of(String value) {
        return new Secret(Objects.requireNonNull(value, "value"));
    }

    /**
     * The value itself.
     *
     * @return the secret value
     */
    public String reveal() {
        return value;
    }

    /**
     * The value as UTF-8 bytes, for keys and HMACs.
     *
     * @return a new array each call
     */
    public byte[] revealBytes() {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    /** Always {@code ******}. */
    @Override
    @JsonValue
    public String toString() {
        return MASK;
    }

    /** Equal when the values are, compared in constant time. */
    @Override
    public boolean equals(Object other) {
        return other instanceof Secret s && MessageDigest.isEqual(revealBytes(), s.revealBytes());
    }

    /** The same for every secret, so a hash doesn't hint at the value. */
    @Override
    public int hashCode() {
        return Secret.class.hashCode();
    }
}
