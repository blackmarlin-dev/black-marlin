package dev.blackmarlin.accounts;

import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.audit.Audit;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.validation.Violations;
import dev.blackmarlin.security.ApiKeys;
import dev.blackmarlin.security.Jwt;
import dev.blackmarlin.security.Sessions;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Accounts with passwords: register, sign in, refresh, sign out. Sign-in returns a short-lived
 * access token (an HS256 JWT signed with {@code auth.jwt-secret}, which the app's
 * {@code JwtAuthenticator} verifies) and a long-lived refresh token, or, for browsers, starts a
 * cookie session (see {@link Sessions}).
 *
 * <ul>
 *   <li>Passwords are Argon2id hashes, re-hashed at sign-in when the settings have been raised.
 *   <li>A wrong email and a wrong password get the same answer, in about the same time.
 *   <li>After {@code lockout-after} wrong passwords in a row, sign-in is refused for
 *       {@code lockout-for}.
 *   <li>Each refresh replaces the refresh token. Presenting a replaced token again means it was
 *       copied, so every token from that sign-in is revoked.
 *   <li>Refresh tokens are random and stored as SHA-256 hashes.
 * </ul>
 *
 * <pre>{@code
 * @Provides
 * static Accounts accounts(Db db, Config config) {
 *     return Accounts.builder(new DatabaseAccountStore(db), new DatabaseRefreshTokenStore(db))
 *         .fromConfig(config)
 *         .build();
 * }
 * }</pre>
 */
public final class Accounts {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();

    /** What sign-in and refresh return; send it to the client as JSON. */
    public record Tokens(String accessToken, String refreshToken, String tokenType, long expiresIn) {

        @Override
        public String toString() {
            return "Tokens[tokenType=" + tokenType + ", expiresIn=" + expiresIn + "]";      // keep tokens out of logs
        }
    }

    private final AccountStore accounts;
    private final RefreshTokenStore refreshTokens;
    private final PasswordHasher hasher;
    // Swapped when auth.jwt-secret rotates; JwtAuthenticator keeps accepting the old one for a while.
    private volatile String secret;
    private final Duration accessTtl;
    private final Duration refreshTtl;
    private final int lockoutAfter;
    private final Duration lockoutFor;
    private final int minPasswordLength;
    private final Clock clock;
    private final Sessions sessions;
    // Verified against when the email is unknown, so both answers take about as long.
    private final String decoyHash;

    private Accounts(Builder b) {
        this.accounts = b.accounts;
        this.refreshTokens = b.refreshTokens;
        this.hasher = b.hasher;
        this.secret = b.secret;
        this.accessTtl = b.accessTtl;
        this.refreshTtl = b.refreshTtl;
        this.lockoutAfter = b.lockoutAfter;
        this.lockoutFor = b.lockoutFor;
        this.minPasswordLength = b.minPasswordLength;
        this.clock = b.clock;
        this.sessions = b.sessions;
        this.decoyHash = hasher.hash(UUID.randomUUID().toString());
    }

    public static Builder builder(AccountStore accounts, RefreshTokenStore refreshTokens) {
        return new Builder(accounts, refreshTokens);
    }

    /** Creates an account. 400 for an invalid email or a weak password, 409 when the email is taken. */
    public Account register(String email, String password) {
        String normalized = normalize(email);
        Violations violations = new Violations();
        if (normalized.length() > 254 || !normalized.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")) {
            violations.add("email", "must be an email address, such as ada@example.com");
        }
        checkPassword(password, violations);
        violations.throwIfAny();
        Account account = new Account(UUID.randomUUID().toString(), normalized, hasher.hash(password), Set.of(),
            clock.instant(), 0, null, false);
        if (!accounts.create(account)) {
            // No email in the event: the log shouldn't list who has an account.
            Audit.failure("account.register", null, Map.of("reason", "email-taken"));
            throw HttpStatusException.conflict("An account with this email already exists. Sign in instead.");
        }
        Audit.success("account.register", account.id(), Map.of());
        return account;
    }

    /** Signs in with email and password for tokens. 401 for either being wrong, 429 while locked. */
    public Tokens signIn(String email, String password) {
        return issue(authenticate(email, password, "token"), ENCODER.encodeToString(random(16)));
    }

    /**
     * Signs in with email and password for a session cookie, which {@link Sessions} checks on
     * later requests. Any session the request had ends. 401 for either being wrong, 429 while locked.
     */
    public Sessions.Started signIn(Context ctx, String email, String password) {
        if (sessions == null) {
            throw new IllegalStateException("Cookie sign-in needs Sessions: build Accounts with .sessions(sessions).");
        }
        return sessions.start(ctx, principal(authenticate(email, password, "session")));
    }

    /**
     * Checks an email and password, with the same rules as sign-in (lockout, same answer for an
     * unknown email and a wrong password, re-hashing), and returns the account.
     */
    public Account authenticate(String email, String password) {
        return authenticate(email, password, "password");
    }

    /** {@link #authenticate(String, String)}, recording an {@code account.sign-in} event with {@code method}. */
    private Account authenticate(String email, String password, String method) {
        Optional<Account> found = accounts.findByEmail(normalize(email));
        if (found.isEmpty()) {
            hasher.verify(password, decoyHash);
            // The attempted email stays out of the log: it may be a password typed into the wrong field.
            Audit.failure("account.sign-in", null, Map.of("method", method, "reason", "unknown-account"));
            throw wrongCredentials();
        }
        Account account = found.get();
        Instant now = clock.instant();
        if (account.lockedUntil() != null && now.isBefore(account.lockedUntil())) {
            long minutes = Math.max(1, (Duration.between(now, account.lockedUntil()).toSeconds() + 59) / 60);
            Audit.denied("account.sign-in", account.id(), Map.of("method", method, "reason", "locked"));
            throw new HttpStatusException(429, "Too many wrong passwords. Try again in " + minutes + " minute"
                + (minutes == 1 ? "" : "s") + ".");
        }
        if (!hasher.verify(password, account.passwordHash())) {
            int failures = accounts.recordFailedSignIn(account.id());
            if (failures >= lockoutAfter) {
                accounts.update(account.withFailures(0, now.plus(lockoutFor)));
                Audit.denied("account.locked", account.id(), Map.of("failures", failures, "for", lockoutFor));
            }
            Audit.failure("account.sign-in", account.id(), Map.of("method", method, "reason", "wrong-password"));
            throw wrongCredentials();
        }
        if (account.disabled()) {
            Audit.denied("account.sign-in", account.id(), Map.of("method", method, "reason", "disabled"));
            throw HttpStatusException.unauthorized("This account is disabled.");
        }
        Account signedIn = account.withFailures(0, null);
        if (hasher.needsRehash(account.passwordHash())) {
            signedIn = signedIn.withPasswordHash(hasher.hash(password));
        }
        if (!signedIn.equals(account)) {
            accounts.update(signedIn);
        }
        Audit.success("account.sign-in", account.id(), Map.of("method", method));
        return signedIn;
    }

    /** Who the account signs in as: its id as subject, its roles, and its email as a claim. */
    public Principal principal(Account account) {
        return new Principal(account.id(), account.roles(), Set.of(), Map.of("email", account.email()));
    }

    /** Replaces a refresh token with a new pair. Reusing a replaced token revokes its whole sign-in. */
    public Tokens refresh(String refreshToken) {
        String hash = ApiKeys.hash(refreshToken == null ? "" : refreshToken);
        RefreshToken stored = refreshTokens.find(hash).orElseThrow(() -> invalidRefresh("isn't known"));
        Instant now = clock.instant();
        if (stored.revoked()) {
            throw invalidRefresh("was revoked");
        }
        if (!now.isBefore(stored.expiresAt())) {
            throw invalidRefresh("expired");
        }
        if (!refreshTokens.markUsed(hash, now)) {
            refreshTokens.revokeFamily(stored.family());
            // A stolen token, or a client that retried badly: either way that sign-in is over.
            Audit.denied("account.refresh-token-reused", stored.accountId(), Map.of("action", "revoked-sign-in"));
            throw HttpStatusException.unauthorized("This refresh token was already used, so every token from that sign-in"
                + " was revoked. Sign in again.");
        }
        Account account = accounts.findById(stored.accountId()).filter(a -> !a.disabled())
            .orElseThrow(() -> invalidRefresh("belongs to an account that is gone or disabled"));
        return issue(account, stored.family());
    }

    /** Revokes the sign-in a refresh token belongs to. Unknown tokens are ignored. */
    public void signOut(String refreshToken) {
        refreshTokens.find(ApiKeys.hash(refreshToken == null ? "" : refreshToken)).ifPresent(t -> {
            refreshTokens.revokeFamily(t.family());
            Audit.success("account.sign-out", t.accountId(), Map.of());
        });
    }

    /**
     * Revokes every refresh token of the account and ends its sessions. Access tokens already
     * issued last until they expire.
     */
    public void signOutEverywhere(String accountId) {
        refreshTokens.revokeAll(accountId);
        if (sessions != null) {
            sessions.endAllFor(accountId);
        }
        Audit.success("account.sign-out-everywhere", accountId, Map.of());
    }

    /** Changes the password after checking the current one, and signs out everywhere: tokens and sessions. */
    public void changePassword(String accountId, String current, String replacement) {
        Account account = find(accountId);
        if (!hasher.verify(current, account.passwordHash())) {
            Audit.failure("account.password-change", accountId, Map.of("reason", "wrong-password"));
            throw HttpStatusException.unauthorized("The current password is wrong.");
        }
        Violations violations = new Violations();
        checkPassword(replacement, violations);
        violations.throwIfAny();
        accounts.update(account.withPasswordHash(hasher.hash(replacement)));
        Audit.success("account.password-change", accountId, Map.of());
        signOutEverywhere(accountId);
    }

    /** The account, or 404. */
    public Account find(String accountId) {
        return accounts.findById(accountId).orElseThrow(() -> HttpStatusException.notFound("No account " + accountId + "."));
    }

    /** Replaces the roles put into the account's access tokens; new tokens carry them. */
    public Account setRoles(String accountId, Set<String> roles) {
        Account updated = find(accountId).withRoles(Names.requireNames(roles));
        accounts.update(updated);
        Audit.success("account.roles-change", accountId, Map.of("roles", Names.join(updated.roles())));
        return updated;
    }

    /** Disables or enables sign-in. Disabling also signs the account out everywhere. */
    public Account setDisabled(String accountId, boolean disabled) {
        Account updated = find(accountId).withDisabled(disabled);
        accounts.update(updated);
        Audit.success(disabled ? "account.disabled" : "account.enabled", accountId, Map.of());
        if (disabled) {
            signOutEverywhere(accountId);
        }
        return updated;
    }

    private Tokens issue(Account account, String family) {
        Instant now = clock.instant();
        Map<String, Object> claims = new HashMap<>();
        claims.put("sub", account.id());
        claims.put("email", account.email());
        claims.put("roles", account.roles().stream().sorted().toList());
        claims.put("iat", now.getEpochSecond());
        claims.put("exp", now.plus(accessTtl).getEpochSecond());
        String refresh = ENCODER.encodeToString(random(32));
        refreshTokens.save(new RefreshToken(ApiKeys.hash(refresh), family, account.id(), now.plus(refreshTtl), null, false));
        return new Tokens(Jwt.sign(claims, secret), refresh, "Bearer", accessTtl.toSeconds());
    }

    private void checkPassword(String password, Violations violations) {
        if (password == null || password.length() < minPasswordLength) {
            violations.add("password", "must have at least " + minPasswordLength + " characters");
        } else if (password.length() > 256) {
            violations.add("password", "must have at most 256 characters");
        } else if (password.isBlank()) {
            violations.add("password", "can't be only spaces");
        }
    }

    private static String normalize(String email) {
        return email == null ? "" : email.strip().toLowerCase(Locale.ROOT);
    }

    private static HttpStatusException wrongCredentials() {
        return HttpStatusException.unauthorized("Wrong email or password.");
    }

    private static HttpStatusException invalidRefresh(String why) {
        return HttpStatusException.unauthorized("This refresh token " + why + ". Sign in again.");
    }

    private static byte[] random(int bytes) {
        byte[] out = new byte[bytes];
        RANDOM.nextBytes(out);
        return out;
    }

    public static final class Builder {
        private final AccountStore accounts;
        private final RefreshTokenStore refreshTokens;
        private PasswordHasher hasher = PasswordHasher.argon2id();
        private String secret;
        private Config config;
        private Duration accessTtl = Duration.ofMinutes(15);
        private Duration refreshTtl = Duration.ofDays(30);
        private int lockoutAfter = 5;
        private Duration lockoutFor = Duration.ofMinutes(15);
        private int minPasswordLength = 8;
        private Clock clock = Clock.systemUTC();
        private Sessions sessions;

        private Builder(AccountStore accounts, RefreshTokenStore refreshTokens) {
            this.accounts = Objects.requireNonNull(accounts, "accounts");
            this.refreshTokens = Objects.requireNonNull(refreshTokens, "refreshTokens");
        }

        /** The HS256 secret access tokens are signed with: the same {@code auth.jwt-secret} JwtAuthenticator verifies. */
        public Builder secret(String secret) {
            this.secret = secret;
            return this;
        }

        public Builder hasher(PasswordHasher hasher) {
            this.hasher = Objects.requireNonNull(hasher);
            return this;
        }

        /** How long an access token works. Default 15 minutes; it can't be revoked, so keep it short. */
        public Builder accessTokenTtl(Duration ttl) {
            this.accessTtl = ttl;
            return this;
        }

        /** How long a refresh token works if unused. Default 30 days. */
        public Builder refreshTokenTtl(Duration ttl) {
            this.refreshTtl = ttl;
            return this;
        }

        /** Lock sign-in for {@code duration} after {@code failures} wrong passwords in a row. Default 5 and 15 minutes. */
        public Builder lockout(int failures, Duration duration) {
            this.lockoutAfter = failures;
            this.lockoutFor = duration;
            return this;
        }

        /** Shortest password accepted. Default 8 (NIST's minimum); passwords up to 256 characters are allowed. */
        public Builder minPasswordLength(int length) {
            this.minPasswordLength = length;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock);
            return this;
        }

        /** Cookie sessions: enables {@link Accounts#signIn(Context, String, String)}, and signing out everywhere ends them. */
        public Builder sessions(Sessions sessions) {
            this.sessions = sessions;
            return this;
        }

        /**
         * Reads {@code auth.jwt-secret} and, optionally, {@code marlin.accounts.access-token-ttl},
         * {@code .refresh-token-ttl}, {@code .lockout-after}, {@code .lockout-for},
         * {@code .min-password-length} and the Argon2id settings {@code .argon2.memory-kib},
         * {@code .argon2.iterations} and {@code .argon2.parallelism}.
         */
        public Builder fromConfig(Config config) {
            this.config = config;
            config.get("auth.jwt-secret").filter(s -> !s.isBlank()).ifPresent(this::secret);
            String p = "marlin.accounts.";
            accessTtl = config.getDuration(p + "access-token-ttl", accessTtl);
            refreshTtl = config.getDuration(p + "refresh-token-ttl", refreshTtl);
            lockoutAfter = config.get(p + "lockout-after").map(Integer::parseInt).orElse(lockoutAfter);
            lockoutFor = config.getDuration(p + "lockout-for", lockoutFor);
            minPasswordLength = config.get(p + "min-password-length").map(Integer::parseInt).orElse(minPasswordLength);
            Optional<String> memory = config.get(p + "argon2.memory-kib");
            if (memory.isPresent() || config.get(p + "argon2.iterations").isPresent()) {
                hasher = PasswordHasher.argon2id(Integer.parseInt(memory.orElse("19456")),
                    Integer.parseInt(config.get(p + "argon2.iterations").orElse("2")),
                    Integer.parseInt(config.get(p + "argon2.parallelism").orElse("1")));
            }
            return this;
        }

        public Accounts build() {
            if (secret == null || secret.length() < 32) {
                throw new IllegalStateException("Accounts signs access tokens with auth.jwt-secret, which needs at least 32"
                    + " characters. Set JWT_SECRET in .env; the app's JwtAuthenticator verifies with the same secret.");
            }
            if (lockoutAfter < 1 || lockoutFor.isNegative() || minPasswordLength < 8) {
                throw new IllegalStateException("Accounts settings are too weak: lockout-after must be 1 or more and"
                    + " min-password-length 8 or more.");
            }
            if (accessTtl.compareTo(Duration.ofHours(1)) > 0) {
                throw new IllegalStateException("access-token-ttl is " + accessTtl + ", but access tokens can't be revoked."
                    + " Keep it at an hour or less and let clients refresh.");
            }
            Accounts accounts = new Accounts(this);
            if (config != null) {
                // A rotated secret signs new access tokens at once; JwtAuthenticator accepts both for the overlap.
                config.watch(java.util.List.of("auth.jwt-secret"), new dev.blackmarlin.core.config.ConfigChange() {
                    @Override
                    public void check(Config fresh) {
                        String next = fresh.get("auth.jwt-secret").orElse("");
                        if (next.length() < 32) {
                            throw new IllegalStateException("Accounts needs auth.jwt-secret to have at least 32 characters, and"
                                + " the new one has " + next.length() + ". Set a long random value");
                        }
                    }

                    @Override
                    public void apply(Config fresh) {
                        accounts.secret = fresh.require("auth.jwt-secret");
                    }
                });
            }
            return accounts;
        }
    }
}
