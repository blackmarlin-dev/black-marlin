package dev.blackmarlin.accounts;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** Accounts and refresh tokens in memory, for tests and trying things out. Lost on restart. */
public final class InMemoryAccountStore implements AccountStore, RefreshTokenStore {

    private final Map<String, Account> byId = new ConcurrentHashMap<>();
    private final Map<String, String> idByEmail = new ConcurrentHashMap<>();
    private final Map<String, RefreshToken> tokens = new ConcurrentHashMap<>();

    @Override
    public Optional<Account> findById(String id) {
        return Optional.ofNullable(byId.get(id));
    }

    @Override
    public Optional<Account> findByEmail(String email) {
        return Optional.ofNullable(idByEmail.get(email)).map(byId::get);
    }

    @Override
    public boolean create(Account account) {
        if (idByEmail.putIfAbsent(account.email(), account.id()) != null) {
            return false;
        }
        byId.put(account.id(), account);
        return true;
    }

    @Override
    public void update(Account account) {
        byId.put(account.id(), account);
    }

    @Override
    public int recordFailedSignIn(String id) {
        Account updated = byId.computeIfPresent(id, (key, a) -> a.withFailures(a.failedSignIns() + 1, a.lockedUntil()));
        return updated == null ? 0 : updated.failedSignIns();
    }

    @Override
    public void save(RefreshToken token) {
        tokens.put(token.hash(), token);
    }

    @Override
    public Optional<RefreshToken> find(String hash) {
        return Optional.ofNullable(tokens.get(hash));
    }

    @Override
    public boolean markUsed(String hash, Instant at) {
        boolean[] marked = {false};
        tokens.computeIfPresent(hash, (h, t) -> {
            if (t.usedAt() != null) {
                return t;
            }
            marked[0] = true;
            return new RefreshToken(t.hash(), t.family(), t.accountId(), t.expiresAt(), at, t.revoked());
        });
        return marked[0];
    }

    @Override
    public void revokeFamily(String family) {
        tokens.replaceAll((h, t) -> t.family().equals(family) ? revoked(t) : t);
    }

    @Override
    public void revokeAll(String accountId) {
        tokens.replaceAll((h, t) -> t.accountId().equals(accountId) ? revoked(t) : t);
    }

    private static RefreshToken revoked(RefreshToken t) {
        return new RefreshToken(t.hash(), t.family(), t.accountId(), t.expiresAt(), t.usedAt(), true);
    }
}
