package dev.blackmarlin.security;

import java.time.Instant;
import java.util.Optional;

/**
 * Where {@link OneTimeCodes} keeps live codes: one per purpose and subject, as a salted hash.
 * {@link InMemoryOneTimeCodeStore} for one instance and tests; marlin-accounts has one on the
 * database for several instances.
 */
public interface OneTimeCodeStore {

    /**
     * A live code.
     *
     * @param hash     {@code <salt>:<sha-256 hex>}, never the code
     * @param attempts wrong tries so far
     */
    record Stored(String purpose, String subject, String hash, Instant issuedAt, Instant expiresAt, int attempts) {

        @Override
        public String toString() {
            return "Stored[purpose=" + purpose + ", subject=" + subject + ", expiresAt=" + expiresAt + ", attempts=" + attempts + "]";
        }
    }

    /** Saves the code, replacing the purpose and subject's previous one. */
    void save(Stored code);

    Optional<Stored> find(String purpose, String subject);

    /**
     * Adds a wrong try to the code with this hash, atomically, and returns the new count; 0 when
     * that code is gone or was replaced.
     */
    int recordAttempt(String purpose, String subject, String hash);

    /**
     * Deletes the code only if it is still the one with this hash. Of two requests with the same
     * code, exactly one gets true, so a code works once.
     */
    boolean consume(String purpose, String subject, String hash);

    void delete(String purpose, String subject);
}
