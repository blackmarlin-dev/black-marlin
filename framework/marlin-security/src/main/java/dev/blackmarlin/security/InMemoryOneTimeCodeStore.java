package dev.blackmarlin.security;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** One-time codes in this instance's memory: for tests, and apps that run one instance. */
public final class InMemoryOneTimeCodeStore implements OneTimeCodeStore {

    private final ConcurrentHashMap<String, Stored> codes = new ConcurrentHashMap<>();

    private static String key(String purpose, String subject) {
        return purpose + '\u0000' + subject;
    }

    @Override
    public void save(Stored code) {
        codes.put(key(code.purpose(), code.subject()), code);
    }

    @Override
    public Optional<Stored> find(String purpose, String subject) {
        return Optional.ofNullable(codes.get(key(purpose, subject)));
    }

    @Override
    public int recordAttempt(String purpose, String subject, String hash) {
        AtomicInteger count = new AtomicInteger();
        codes.computeIfPresent(key(purpose, subject), (k, c) -> {
            if (!c.hash().equals(hash)) {
                return c;
            }
            count.set(c.attempts() + 1);
            return new Stored(c.purpose(), c.subject(), c.hash(), c.issuedAt(), c.expiresAt(), c.attempts() + 1);
        });
        return count.get();
    }

    @Override
    public boolean consume(String purpose, String subject, String hash) {
        AtomicBoolean consumed = new AtomicBoolean();
        codes.computeIfPresent(key(purpose, subject), (k, c) -> {
            if (!c.hash().equals(hash)) {
                return c;
            }
            consumed.set(true);
            return null;
        });
        return consumed.get();
    }

    @Override
    public void delete(String purpose, String subject) {
        codes.remove(key(purpose, subject));
    }
}
