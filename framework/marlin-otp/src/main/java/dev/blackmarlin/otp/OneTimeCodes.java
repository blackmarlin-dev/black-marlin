package dev.blackmarlin.security;

import dev.blackmarlin.core.audit.Audit;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.HttpStatusException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Short numeric codes that confirm something once: an email address, a phone number, a sign-in.
 * The app sends the code (by email or SMS) and checks what the user types:
 *
 * <pre>{@code
 * OneTimeCodes.Issued issued = codes.issue("verify-email", account.id());
 * mailer.send(Email.to(address).subject("Your code").text("Your code is " + issued.code()));
 * ...
 * if (!codes.verify("verify-email", account.id(), submitted)) { ... }
 * }</pre>
 *
 * <ul>
 *   <li>One live code per purpose and subject: issuing again replaces it, but not sooner than
 *       {@code resend-after} (30 seconds), which is a 429.
 *   <li>A code lasts {@code ttl} (10 minutes) and allows {@code max-attempts} (5) wrong tries,
 *       then it's gone, so guessing six digits has 5 chances in a million per code.
 *   <li>A right code works once. The store keeps a salted SHA-256 hash, never the code.
 * </ul>
 *
 * <p>Settings under {@code marlin.one-time-codes}: {@code length}, {@code ttl},
 * {@code max-attempts}, {@code resend-after}.
 */
public final class OneTimeCodes {

    private static final SecureRandom RANDOM = new SecureRandom();

    /** A new code, to send to the user. {@code toString} leaves the code out, so it doesn't reach logs. */
    public record Issued(String code, Instant expiresAt) {

        @Override
        public String toString() {
            return "Issued[expiresAt=" + expiresAt + "]";
        }
    }

    private final OneTimeCodeStore store;
    private final int length;
    private final Duration ttl;
    private final int maxAttempts;
    private final Duration resendAfter;
    private final Clock clock;

    private OneTimeCodes(Builder b) {
        this.store = b.store;
        this.length = b.length;
        this.ttl = b.ttl;
        this.maxAttempts = b.maxAttempts;
        this.resendAfter = b.resendAfter;
        this.clock = b.clock;
    }

    public static Builder builder(OneTimeCodeStore store) {
        return new Builder(store);
    }

    /** How long a code lasts. */
    public Duration ttl() {
        return ttl;
    }

    /**
     * A new code for {@code purpose} and {@code subject}, replacing any live one.
     *
     * @throws HttpStatusException 429 when the last code was issued less than {@code resend-after} ago
     */
    public Issued issue(String purpose, String subject) {
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(subject, "subject");
        Instant now = clock.instant();
        Optional<OneTimeCodeStore.Stored> last = store.find(purpose, subject);
        if (last.isPresent() && now.isBefore(last.get().issuedAt().plus(resendAfter)) && now.isBefore(last.get().expiresAt())) {
            long seconds = Math.max(1, Duration.between(now, last.get().issuedAt().plus(resendAfter)).toSeconds());
            throw new HttpStatusException(429, "A code was sent moments ago. Wait " + seconds + " second"
                + (seconds == 1 ? "" : "s") + " before asking for another.");
        }
        StringBuilder code = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            code.append((char) ('0' + RANDOM.nextInt(10)));
        }
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        String encodedSalt = Base64.getUrlEncoder().withoutPadding().encodeToString(salt);
        Instant expiresAt = now.plus(ttl);
        store.save(new OneTimeCodeStore.Stored(purpose, subject, encodedSalt + ":" + digest(encodedSalt, code.toString()),
            now, expiresAt, 0));
        return new Issued(code.toString(), expiresAt);
    }

    /**
     * Whether {@code code} is the live code for {@code purpose} and {@code subject}. A right code
     * is used up; a wrong one counts toward {@code max-attempts}, after which the code is gone.
     */
    public boolean verify(String purpose, String subject, String code) {
        Optional<OneTimeCodeStore.Stored> found = store.find(purpose, subject);
        if (found.isEmpty()) {
            return false;
        }
        OneTimeCodeStore.Stored stored = found.get();
        if (!clock.instant().isBefore(stored.expiresAt()) || stored.attempts() >= maxAttempts) {
            store.delete(purpose, subject);
            return false;
        }
        String typed = code == null ? "" : code.strip().replace(" ", "").replace("-", "");
        int colon = stored.hash().indexOf(':');
        String expected = stored.hash().substring(colon + 1);
        boolean right = MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
            digest(stored.hash().substring(0, colon), typed).getBytes(StandardCharsets.US_ASCII));
        if (right) {
            return store.consume(purpose, subject, stored.hash());
        }
        int attempts = store.recordAttempt(purpose, subject, stored.hash());
        if (attempts >= maxAttempts) {
            store.delete(purpose, subject);
            Audit.denied("one-time-code.exhausted", subject, Map.of("purpose", purpose, "attempts", attempts));
        }
        return false;
    }

    /** Removes the live code, such as when the user cancels. */
    public void cancel(String purpose, String subject) {
        store.delete(purpose, subject);
    }

    private static String digest(String salt, String code) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update(salt.getBytes(StandardCharsets.US_ASCII));
            return HexFormat.of().formatHex(sha.digest(code.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static final class Builder {
        private final OneTimeCodeStore store;
        private int length = 6;
        private Duration ttl = Duration.ofMinutes(10);
        private int maxAttempts = 5;
        private Duration resendAfter = Duration.ofSeconds(30);
        private Clock clock = Clock.systemUTC();

        private Builder(OneTimeCodeStore store) {
            this.store = Objects.requireNonNull(store, "store");
        }

        /** Digits per code, 6 to 10. */
        public Builder length(int digits) {
            if (digits < 6 || digits > 10) {
                throw new IllegalArgumentException("marlin.one-time-codes.length is " + digits + ". Use 6 to 10 digits.");
            }
            this.length = digits;
            return this;
        }

        public Builder ttl(Duration ttl) {
            if (ttl.isNegative() || ttl.isZero() || ttl.compareTo(Duration.ofHours(24)) > 0) {
                throw new IllegalArgumentException("marlin.one-time-codes.ttl is " + ttl + ". Use a positive time up to"
                    + " PT24H; codes are short-lived, usually PT10M.");
            }
            this.ttl = ttl;
            return this;
        }

        /** Wrong tries a code allows before it's gone, 1 to 10. */
        public Builder maxAttempts(int attempts) {
            if (attempts < 1 || attempts > 10) {
                throw new IllegalArgumentException("marlin.one-time-codes.max-attempts is " + attempts + ". Use 1 to 10.");
            }
            this.maxAttempts = attempts;
            return this;
        }

        /** The least time between two codes for the same purpose and subject. */
        public Builder resendAfter(Duration wait) {
            if (wait.isNegative()) {
                throw new IllegalArgumentException("marlin.one-time-codes.resend-after can't be negative. Use PT0S to allow"
                    + " resending at once.");
            }
            this.resendAfter = wait;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = clock;
            return this;
        }

        /** Reads {@code marlin.one-time-codes.*}. */
        public Builder fromConfig(Config config) {
            length(config.getInt("marlin.one-time-codes.length", length));
            ttl(config.getDuration("marlin.one-time-codes.ttl", ttl));
            maxAttempts(config.getInt("marlin.one-time-codes.max-attempts", maxAttempts));
            resendAfter(config.getDuration("marlin.one-time-codes.resend-after", resendAfter));
            return this;
        }

        public OneTimeCodes build() {
            return new OneTimeCodes(this);
        }
    }
}
