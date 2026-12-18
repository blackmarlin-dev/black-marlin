package dev.blackmarlin.accounts;

import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.audit.Audit;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.security.ApiKey;
import dev.blackmarlin.security.ApiKeyStore;
import dev.blackmarlin.security.ApiKeys;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * API keys issued at runtime and kept in the {@code marlin_api_keys} table, hashed. Give it to
 * {@code ApiKeyAuthenticator.builder().store(...)} so the keys sign callers in.
 *
 * <pre>{@code
 * IssuedApiKeys.Issued issued = keys.issue("billing-sync", Principal.of("service:billing", "SERVICE"), null);
 * return issued.key();      // show it once; only the hash is stored
 * }</pre>
 */
public final class IssuedApiKeys implements ApiKeyStore {

    /** A newly issued key. {@code key} is the only copy; toString leaves it out. */
    public record Issued(String id, String key, IssuedKey details) {

        @Override
        public String toString() {
            return "Issued[id=" + id + ", details=" + details + "]";
        }
    }

    /** A stored key, without the key itself. */
    public record IssuedKey(String id, String name, String subject, Set<String> roles, Set<String> permissions,
                            Instant createdAt, Instant expiresAt, Instant revokedAt) {
    }

    private static final String COLUMNS = "id, hash, name, subject, roles, permissions, created_at, expires_at, revoked_at";

    private final Db db;
    private final String prefix;
    private final Clock clock;

    public IssuedApiKeys(Db db) {
        this(db, "mk_", Clock.systemUTC());
    }

    /** {@code prefix} starts every key, so leaked keys are easy to spot by secret scanners. */
    public IssuedApiKeys(Db db, String prefix, Clock clock) {
        this.db = Objects.requireNonNull(db);
        this.prefix = Objects.requireNonNull(prefix);
        this.clock = Objects.requireNonNull(clock);
    }

    /** Issues a key that signs in as {@code principal} until {@code expiresAt} (null for never). */
    public Issued issue(String name, Principal principal, Instant expiresAt) {
        if (name == null || name.isBlank() || name.length() > 200) {
            throw new IllegalArgumentException("Give the key a name of 1 to 200 characters, such as \"billing-sync\","
                + " so you can tell keys apart when revoking one.");
        }
        Names.requireNames(principal.roles());
        Names.requireNames(principal.permissions());
        ApiKeys.NewKey key = ApiKeys.generate(prefix);
        IssuedKey details = new IssuedKey(UUID.randomUUID().toString(), name, principal.subject(), principal.roles(),
            principal.permissions(), clock.instant(), expiresAt, null);
        db.update("insert into marlin_api_keys (" + COLUMNS + ") values (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            details.id(), key.hash(), name, details.subject(), Names.join(details.roles()),
            Names.join(details.permissions()), Times.of(details.createdAt()), Times.of(expiresAt), null);
        Map<String, Object> audit = new LinkedHashMap<>();
        audit.put("name", name);
        audit.put("subject", details.subject());
        audit.put("roles", Names.join(details.roles()));
        audit.put("expires", expiresAt);
        Audit.success("api-key.issued", details.id(), audit);
        return new Issued(details.id(), key.key(), details);
    }

    /** Stops the key working at once. False when there is no such key or it was already revoked. */
    public boolean revoke(String id) {
        boolean revoked = db.update("update marlin_api_keys set revoked_at = ? where id = ? and revoked_at is null",
            Times.of(clock.instant()), id) == 1;
        if (revoked) {
            Audit.success("api-key.revoked", id, Map.of());
        }
        return revoked;
    }

    /** The keys issued to this subject, newest first, revoked ones included. */
    public List<IssuedKey> issuedTo(String subject) {
        return db.query("select " + COLUMNS + " from marlin_api_keys where subject = ? order by created_at desc",
            IssuedApiKeys::details, subject);
    }

    /** One key's details, by id. */
    public Optional<IssuedKey> details(String id) {
        return db.queryOne("select " + COLUMNS + " from marlin_api_keys where id = ?", IssuedApiKeys::details, id);
    }

    @Override
    public Optional<ApiKey> find(String hash) {
        return db.queryOne("select " + COLUMNS + " from marlin_api_keys where hash = ? and revoked_at is null",
            row -> new ApiKey(row.getString("hash"), principal(details(row)), Times.read(row, "expires_at")), hash);
    }

    private static Principal principal(IssuedKey key) {
        return new Principal(key.subject(), key.roles(), key.permissions(), Map.of("api_key", key.id()));
    }

    private static IssuedKey details(ResultSet row) throws SQLException {
        return new IssuedKey(row.getString("id"), row.getString("name"), row.getString("subject"),
            Names.split(row.getString("roles")), Names.split(row.getString("permissions")),
            Times.read(row, "created_at"), Times.read(row, "expires_at"), Times.read(row, "revoked_at"));
    }
}
