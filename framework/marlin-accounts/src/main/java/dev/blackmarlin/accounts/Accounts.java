package dev.blackmarlin.accounts;

import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.audit.Audit;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.validation.Violations;
import dev.blackmarlin.security.ApiKeys;
import dev.blackmarlin.security.Jwt;
import dev.blackmarlin.security.PasswordHasher;
import dev.blackmarlin.security.Sessions;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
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
 *   <li>With second factors ({@code marlin add mfa}, or {@link Builder#secondFactors}), accounts that set one up get a
 *       {@link SecondFactorRequired} challenge instead of tokens, and finish with
 *       {@link #completeSignIn(String, String, String)}. Wrong codes count with wrong passwords.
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

    /** What sign-in returns: tokens or a session, or a request for the second factor. */
    public sealed interface SignIn permits TokenSignIn, SessionSignIn {
    }

    /** What token sign-in returns: {@link Tokens}, or {@link SecondFactorRequired}. */
    public sealed interface TokenSignIn extends SignIn permits Tokens, SecondFactorRequired {
    }

    /** What session sign-in returns: {@link SessionStarted}, or {@link SecondFactorRequired}. */
    public sealed interface SessionSignIn extends SignIn permits SessionStarted, SecondFactorRequired {
    }

    /** What sign-in and refresh return; send it to the client as JSON. */
    public record Tokens(String accessToken, String refreshToken, String tokenType, long expiresIn) implements TokenSignIn {

        @Override
        public String toString() {
            return "Tokens[tokenType=" + tokenType + ", expiresIn=" + expiresIn + "]";      // keep tokens out of logs
        }
    }

    /** A browser signed in with a session cookie; keep {@code csrfToken} for requests that change things. */
    public record SessionStarted(String csrfToken, Instant expiresAt) implements SessionSignIn {

        @Override
        public String toString() {
            return "SessionStarted[expiresAt=" + expiresAt + "]";
        }
    }

    /**
     * The password was right, and the account has a second factor: send {@code challenge} back
     * with a code from one of {@code methods} ({@code totp}, {@code email}, {@code sms},
     * {@code recovery}) within {@code expiresIn} seconds. Nothing is signed in yet.
     */
    public record SecondFactorRequired(String challenge, List<String> methods, long expiresIn)
        implements TokenSignIn, SessionSignIn {

        @Override
        public String toString() {
            return "SecondFactorRequired[methods=" + methods + "]";
        }
    }

    private static final Duration CHALLENGE_TTL = Duration.ofMinutes(5);
    // The password hash of an account that signs in through a provider only: no password matches it.
    static final String NO_PASSWORD = "!none";

    private final AccountStore accounts;
    private final RefreshTokenStore refreshTokens;
    private final PasswordHasher hasher;
    // Swapped when auth.jwt-secret rotates; JwtAuthenticator keeps accepting the old one for a while.
    private volatile String secret;
    private final Duration accessTtl;
    private final String tokenIssuer;
    private final String audience;
    private final Duration refreshTtl;
    private final int lockoutAfter;
    private final Duration lockoutFor;
    private final int minPasswordLength;
    private final Clock clock;
    private final Sessions sessions;
    // Verified against when the email is unknown, so both answers take about as long.
    private final String decoyHash;
    // Null when second factors aren't set up.
    // Second factors: from the builder, or connected as the app starts (SecondFactorSetup); null without them.
    private volatile Mfa mfa;
    private final String issuer;
    private final CodeSender codeSender;
    // The caller's devices (ADR 0059), connected by marlin-devices; null without it.
    private volatile SignInDevices devices;

    private Accounts(Builder b) {
        this.accounts = b.accounts;
        this.refreshTokens = b.refreshTokens;
        this.hasher = b.hasher;
        this.secret = b.secret;
        this.accessTtl = b.accessTtl;
        this.tokenIssuer = b.tokenIssuer;
        this.audience = b.audience;
        this.refreshTtl = b.refreshTtl;
        this.lockoutAfter = b.lockoutAfter;
        this.lockoutFor = b.lockoutFor;
        this.minPasswordLength = b.minPasswordLength;
        this.clock = b.clock;
        this.sessions = b.sessions;
        this.decoyHash = hasher.hash(UUID.randomUUID().toString());
        this.issuer = b.issuer;
        this.codeSender = b.codeSender;
        this.mfa = b.factors == null ? null : new Mfa(b.factors, b.codes, b.codeSender, b.accounts, b.issuer, b.clock);
    }

    /**
     * Setting up and turning off second factors.
     *
     * @throws IllegalStateException when Accounts was built without {@code .secondFactors(...)}
     */
    public Mfa mfa() {
        Mfa m = mfa;
        if (m == null) {
            throw new IllegalStateException("Second factors aren't set up. Run `marlin add mfa`, which provides a"
                + " SecondFactorSetup, or build Accounts with .secondFactors(new DatabaseSecondFactorStore(db), codes).");
        }
        return m;
    }

    /** Whether second factors are set up, so accounts can turn one on. */
    public boolean hasSecondFactors() {
        return mfa != null;
    }

    /**
     * Turns on second factors with the app's {@link SecondFactorSetup} (ADR 0072). marlin-accounts
     * calls it as the app starts; apps don't.
     *
     * @throws IllegalStateException when Accounts was also built with {@code .secondFactors(...)}
     */
    public void secondFactors(SecondFactorSetup setup) {
        if (mfa != null) {
            throw new IllegalStateException("Second factors are set up twice: Accounts was built with .secondFactors(...),"
                + " and the app also provides a SecondFactorSetup (MfaModule). Keep one: delete .secondFactors(...) from"
                + " AccountsModule.");
        }
        mfa = new Mfa(setup.store(), setup.codes(), setup.sender() != null ? setup.sender() : codeSender, accounts, issuer, clock);
    }

    /**
     * Connects the caller's devices to sign-in (ADR 0059): new devices can be refused or asked for
     * a second factor, and trusted ones skip it. marlin-devices calls it as the app starts.
     */
    public void devices(SignInDevices devices) {
        this.devices = devices;
    }

    /** Ends one sign-in by its refresh-token family, such as when its device is signed out. Unknown families are ignored. */
    public void endSignIn(String family) {
        refreshTokens.revokeFamily(family);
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

    /**
     * Signs in with email and password for tokens, or answers {@link SecondFactorRequired} when the
     * account has a second factor. 401 for either being wrong, 429 while locked.
     */
    public TokenSignIn signIn(String email, String password) {
        Account account = authenticate(email, password, "token");
        Optional<SecondFactorRequired> required = secondFactorFor(account, "token");
        if (required.isPresent()) {
            return required.get();
        }
        return signedIn(account, List.of("pwd"));
    }

    /**
     * Signs in with email and password for a session cookie, which {@link Sessions} checks on
     * later requests, or answers {@link SecondFactorRequired}. Any session the request had ends.
     * 401 for either being wrong, 429 while locked.
     */
    public SessionSignIn signIn(Context ctx, String email, String password) {
        requireSessions();
        Account account = authenticate(email, password, "session");
        Optional<SecondFactorRequired> required = secondFactorFor(account, "session");
        if (required.isPresent()) {
            return required.get();
        }
        return startSession(ctx, account, List.of("pwd"));
    }

    /**
     * Finishes a token sign-in with the challenge from {@link #signIn(String, String)} and a code:
     * from the authenticator app ({@code totp}), sent by {@code email} or {@code sms} (see
     * {@link #sendSignInCode}), or a {@code recovery} code. 401 for a wrong code or an expired
     * challenge; wrong codes count toward the lockout.
     */
    public Tokens completeSignIn(String challenge, String method, String code) {
        Challenged challenged = fromChallenge(challenge, "token");
        Confirmed confirmed = confirm(challenged, method, code, "sign-in");
        return signedIn(confirmed.account(), confirmed.amr());
    }

    /** Finishes a session sign-in, as {@link #completeSignIn(String, String, String)} does for tokens. */
    public SessionStarted completeSignIn(Context ctx, String challenge, String method, String code) {
        requireSessions();
        Confirmed confirmed = confirm(fromChallenge(challenge, "session"), method, code, "sign-in");
        return startSession(ctx, confirmed.account(), confirmed.amr());
    }

    /** Sends a sign-in code for the challenge by {@code email} or {@code sms}; returns when it expires. 429 when asked again too soon. */
    public Instant sendSignInCode(String challenge, String method) {
        Challenged challenged = fromChallenge(challenge, null);
        return mfa().send(challenged.account(), method, challenged.emailOnly());
    }

    /**
     * Confirms a second factor again for a signed-in account, for routes with
     * {@code @SecondFactor(within = ...)}, and returns new tokens whose {@code auth_time} is now.
     */
    public Tokens stepUp(String accountId, String method, String code) {
        Confirmed confirmed = confirm(find(accountId), method, code, "step-up", false);
        return signedIn(confirmed.account(), confirmed.amr());
    }

    /** {@link #stepUp(String, String, String)} for a browser: starts a new session, as signing in does. */
    public SessionStarted stepUp(Context ctx, String accountId, String method, String code) {
        requireSessions();
        Confirmed confirmed = confirm(find(accountId), method, code, "step-up", false);
        return startSession(ctx, confirmed.account(), confirmed.amr());
    }

    /** Sends a code by {@code email} or {@code sms} for {@link #stepUp}; returns when it expires. */
    public Instant sendStepUpCode(String accountId, String method) {
        return mfa().send(find(accountId), method);
    }

    /**
     * Creates an account that signs in through an identity provider only, without a password:
     * password sign-in answers as for a wrong password. 409 when the email is taken.
     */
    public Account registerWithoutPassword(String email) {
        String normalized = normalize(email);
        Account account = new Account(UUID.randomUUID().toString(), normalized, NO_PASSWORD, Set.of(), clock.instant(), 0, null,
            false);
        if (!accounts.create(account)) {
            Audit.failure("account.register", null, Map.of("reason", "email-taken", "method", "provider"));
            throw HttpStatusException.conflict("An account with this email already exists. Sign in instead.");
        }
        Audit.success("account.register", account.id(), Map.of("method", "provider"));
        return account;
    }

    /** Whether the account has a password, rather than signing in through providers only. */
    public boolean hasPassword(Account account) {
        return !NO_PASSWORD.equals(account.passwordHash());
    }

    /** The account with this email, trimmed and lower-cased first. */
    public Optional<Account> findByEmail(String email) {
        return accounts.findByEmail(normalize(email));
    }

    /**
     * Signs in an account that an identity provider vouched for ({@code via}, such as
     * {@code google}): tokens, or the second-factor challenge when the account has one. 401 when
     * disabled, 429 while locked.
     */
    public TokenSignIn signInVia(Account account, String via) {
        Account checked = vouched(account, via, "token");
        Optional<SecondFactorRequired> required = secondFactorFor(checked, "token-fed");
        if (required.isPresent()) {
            return required.get();
        }
        return signedIn(checked, List.of("fed"));
    }

    /** {@link #signInVia(Account, String)} for a browser: a session, or the challenge. */
    public SessionSignIn signInVia(Context ctx, Account account, String via) {
        requireSessions();
        Account checked = vouched(account, via, "session");
        Optional<SecondFactorRequired> required = secondFactorFor(checked, "session-fed");
        if (required.isPresent()) {
            return required.get();
        }
        return startSession(ctx, checked, List.of("fed"));
    }

    private Account vouched(Account account, String via, String kind) {
        Account current = find(account.id());
        refuseIfLocked(current, kind);
        if (current.disabled()) {
            Audit.denied("account.sign-in", current.id(), Map.of("method", kind, "via", via, "reason", "disabled"));
            throw HttpStatusException.unauthorized("This account is disabled.");
        }
        Audit.success("account.sign-in", current.id(), Map.of("method", kind, "via", via));
        return current;
    }

    /**
     * Checks an email and password, with the same rules as sign-in (lockout, same answer for an
     * unknown email and a wrong password, re-hashing), and returns the account.
     */
    public Account authenticate(String email, String password) {
        return authenticate(email, password, "password");
    }

    /** An account whose second factor was right, and the {@code amr} it signs in with. */
    private record Confirmed(Account account, List<String> amr) {
    }

    /**
     * Checks a second factor for {@code action}: 429 while locked, 401 for a wrong code, which
     * counts toward the lockout. A right one clears the wrong-password count.
     */
    private Confirmed confirm(Challenged challenged, String method, String code, String action) {
        Confirmed confirmed = confirm(challenged.account(), method, code, action, challenged.emailOnly());
        // The first factor was a provider's sign-in rather than the password.
        return challenged.federated() ? new Confirmed(confirmed.account(), confirmed.amr().stream()
            .map(m -> m.equals("pwd") ? "fed" : m).toList()) : confirmed;
    }

    private Confirmed confirm(Account account, String method, String code, String action, boolean emailOnly) {
        refuseIfLocked(account, action);
        if (account.disabled()) {
            throw HttpStatusException.unauthorized("This account is disabled.");
        }
        Optional<List<String>> amr = mfa().verify(account, method, code, emailOnly);
        if (amr.isEmpty()) {
            recordFailure(account, action, "wrong-code", method);
            throw HttpStatusException.unauthorized("Wrong or expired code. Try the current code, or another method.");
        }
        Account cleared = account.withFailures(0, null);
        if (!cleared.equals(account)) {
            accounts.update(cleared);
        }
        Audit.success("account.second-factor", account.id(), Map.of("method", method, "for", action));
        return new Confirmed(cleared, amr.get());
    }

    private Optional<SecondFactorRequired> secondFactorFor(Account account, String kind) {
        Mfa m = mfa;
        Optional<SecondFactors> factors = m == null ? Optional.empty() : m.active(account.id());
        SignInDevices d = devices;
        SignInDevices.Ask ask = d == null ? SignInDevices.Ask.AS_USUAL : d.check(account, factors.isPresent());
        if (ask == SignInDevices.Ask.SKIP_SECOND_FACTOR) {
            // authenticate() kept the wrong-password count for the factor that's now skipped.
            if (factors.isPresent() && (account.failedSignIns() > 0 || account.lockedUntil() != null)) {
                accounts.update(account.withFailures(0, null));
            }
            return Optional.empty();
        }
        if (factors.isPresent()) {
            return Optional.of(new SecondFactorRequired(challenge(account, kind, false), m.methods(factors.get()),
                CHALLENGE_TTL.toSeconds()));
        }
        if (ask == SignInDevices.Ask.SECOND_FACTOR) {
            // A new device, and no factor set up: a code by email stands in for one.
            if (m == null || !m.sendsEmail()) {
                Audit.denied("account.sign-in", account.id(), Map.of("method", kind, "reason", "new-device-without-second-factor"));
                throw new HttpStatusException(403, "Signing in on a new device needs a second factor, and this account has"
                    + " none. Sign in on a device you've used before and set one up, or ask an administrator.");
            }
            return Optional.of(new SecondFactorRequired(challenge(account, kind, true), List.of("email"), CHALLENGE_TTL.toSeconds()));
        }
        return Optional.empty();
    }

    /**
     * A challenge names the account, the kind of sign-in and when it expires, signed with a key
     * derived from auth.jwt-secret. It isn't a JWT, so it can never pass as an access token.
     */
    private String challenge(Account account, String kind, boolean emailOnly) {
        String payload = "1|" + account.id() + "|" + kind + "|" + clock.instant().plus(CHALLENGE_TTL).getEpochSecond() + "|"
            + ENCODER.encodeToString(random(12)) + "|" + (emailOnly ? "email" : "");
        String encoded = ENCODER.encodeToString(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return encoded + "." + ENCODER.encodeToString(challengeMac(encoded));
    }

    /**
     * A challenge's account, whether its first factor was a provider's sign-in (kind {@code token-fed}),
     * and whether an emailed code stands in for a second factor the account doesn't have.
     */
    private record Challenged(Account account, boolean federated, boolean emailOnly) {
    }

    /** The account a challenge names, for {@code kind} ("token", "session", or null for either). 401 when it's invalid or expired. */
    private Challenged fromChallenge(String challenge, String kind) {
        HttpStatusException invalid = HttpStatusException.unauthorized("This sign-in expired or isn't valid. Sign in with"
            + " your password again.");
        if (challenge == null || challenge.indexOf('.') < 0) {
            throw invalid;
        }
        String encoded = challenge.substring(0, challenge.indexOf('.'));
        byte[] mac;
        String[] parts;
        try {
            mac = Base64.getUrlDecoder().decode(challenge.substring(challenge.indexOf('.') + 1));
            parts = new String(Base64.getUrlDecoder().decode(encoded), java.nio.charset.StandardCharsets.UTF_8).split("\\|", -1);
        } catch (IllegalArgumentException e) {
            throw invalid;
        }
        if (!java.security.MessageDigest.isEqual(mac, challengeMac(encoded)) || parts.length != 6 || !parts[0].equals("1")
                || (kind != null && !parts[2].equals(kind) && !parts[2].equals(kind + "-fed"))
                || clock.instant().getEpochSecond() >= Long.parseLong(parts[3])) {
            throw invalid;
        }
        return new Challenged(accounts.findById(parts[1]).orElseThrow(() -> invalid), parts[2].endsWith("-fed"),
            parts[5].equals("email"));
    }

    private byte[] challengeMac(String encoded) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(secret.getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] key = mac.doFinal("marlin-accounts second-factor challenge".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            mac.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(encoded.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private void requireSessions() {
        if (sessions == null) {
            throw new IllegalStateException("Cookie sign-in needs Sessions: build Accounts with .sessions(sessions).");
        }
    }

    private SessionStarted startSession(Context ctx, Account account, List<String> amr) {
        Sessions.Started started = sessions.start(ctx, principal(account, amr, clock.instant()));
        SignInDevices d = devices;
        if (d != null) {
            d.signedIn(account, null, sessions.current(ctx).map(dev.blackmarlin.security.Session::idHash).orElse(null), amr);
        }
        return new SessionStarted(started.csrfToken(), started.expiresAt());
    }

    /** Issues tokens for a new sign-in, its own refresh-token family, and tells the devices. */
    private Tokens signedIn(Account account, List<String> amr) {
        String family = ENCODER.encodeToString(random(16));
        Tokens tokens = issue(account, family, amr, clock.instant());
        SignInDevices d = devices;
        if (d != null) {
            d.signedIn(account, family, null, amr);
        }
        return tokens;
    }

    private void refuseIfLocked(Account account, String method) {
        Instant now = clock.instant();
        if (account.lockedUntil() != null && now.isBefore(account.lockedUntil())) {
            long minutes = Math.max(1, (Duration.between(now, account.lockedUntil()).toSeconds() + 59) / 60);
            Audit.denied("account.sign-in", account.id(), Map.of("method", method, "reason", "locked"));
            throw new HttpStatusException(429, "Too many wrong passwords or codes. Try again in " + minutes + " minute"
                + (minutes == 1 ? "" : "s") + ".");
        }
    }

    /** Counts a wrong password or code, locking the account after {@code lockout-after} in a row. */
    private void recordFailure(Account account, String method, String reason, String factor) {
        int failures = accounts.recordFailedSignIn(account.id());
        if (failures >= lockoutAfter) {
            accounts.update(account.withFailures(0, clock.instant().plus(lockoutFor)));
            Audit.denied("account.locked", account.id(), Map.of("failures", failures, "for", lockoutFor));
        }
        Map<String, Object> details = new HashMap<>(Map.of("method", method, "reason", reason));
        if (factor != null) {
            details.put("factor", factor);
        }
        Audit.failure("account.sign-in", account.id(), details);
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
        refuseIfLocked(account, method);
        boolean noPassword = NO_PASSWORD.equals(account.passwordHash());
        if (noPassword) {
            hasher.verify(password, decoyHash);       // as long as a real check, so it doesn't show
        }
        if (noPassword || !hasher.verify(password, account.passwordHash())) {
            recordFailure(account, method, "wrong-password", null);
            throw wrongCredentials();
        }
        if (account.disabled()) {
            Audit.denied("account.sign-in", account.id(), Map.of("method", method, "reason", "disabled"));
            throw HttpStatusException.unauthorized("This account is disabled.");
        }
        // With a second factor still to come, the count stays: a right password mustn't reset wrong codes.
        Mfa m = mfa;
        boolean pending = m != null && m.active(account.id()).isPresent();
        Account signedIn = pending ? account : account.withFailures(0, null);
        if (hasher.needsRehash(account.passwordHash())) {
            signedIn = signedIn.withPasswordHash(hasher.hash(password));
        }
        if (!signedIn.equals(account)) {
            accounts.update(signedIn);
        }
        Audit.success("account.sign-in", account.id(), pending ? Map.of("method", method, "secondFactor", "pending")
            : Map.of("method", method));
        return signedIn;
    }

    /** Who the account signs in as: its id as subject, its roles, and its email as a claim. */
    public Principal principal(Account account) {
        return new Principal(account.id(), account.roles(), Set.of(), Map.of("email", account.email()));
    }

    /** {@link #principal(Account)} with how and when it signed in, the {@code amr} and {@code auth_time} claims. */
    public Principal principal(Account account, List<String> amr, Instant authTime) {
        return new Principal(account.id(), account.roles(), Set.of(), Map.of("email", account.email(), "amr", List.copyOf(amr),
            "auth_time", authTime.getEpochSecond()));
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
        return issue(account, stored.family(), stored.amr(), stored.authTime());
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

    private Tokens issue(Account account, String family, List<String> amr, Instant authTime) {
        Instant now = clock.instant();
        Map<String, Object> claims = new HashMap<>();
        claims.put("sub", account.id());
        claims.put("email", account.email());
        claims.put("roles", account.roles().stream().sorted().toList());
        claims.put("iat", now.getEpochSecond());
        claims.put("exp", now.plus(accessTtl).getEpochSecond());
        if (tokenIssuer != null) {
            claims.put("iss", tokenIssuer);
        }
        if (audience != null) {
            claims.put("aud", audience);
        }
        if (!amr.isEmpty()) {
            claims.put("amr", amr);
        }
        if (authTime != null) {
            claims.put("auth_time", authTime.getEpochSecond());
        }
        String refresh = ENCODER.encodeToString(random(32));
        refreshTokens.save(new RefreshToken(ApiKeys.hash(refresh), family, account.id(), now.plus(refreshTtl), null, false,
            amr, authTime));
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
        private SecondFactorStore factors;
        private dev.blackmarlin.otp.OneTimeCodes codes;
        private CodeSender codeSender;
        private String issuer = "Black Marlin app";
        private String tokenIssuer;
        private String audience;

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

        /**
         * The {@code aud} access tokens carry. Set it when the app's JwtAuthenticator has an
         * audience ({@code auth.audience}), or it would turn the app's own tokens away.
         */
        public Builder audience(String audience) {
            this.audience = audience == null || audience.isBlank() ? null : audience;
            return this;
        }

        /** The {@code iss} access tokens carry, for a JwtAuthenticator that checks {@code auth.issuer}. */
        public Builder tokenIssuer(String issuer) {
            this.tokenIssuer = issuer == null || issuer.isBlank() ? null : issuer;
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

        /**
         * Turns on second factors: accounts that set one up are asked for it at sign-in.
         * {@code codes} keeps the codes sent by email and SMS; it may be null without a {@link #codeSender}.
         */
        public Builder secondFactors(SecondFactorStore store, dev.blackmarlin.otp.OneTimeCodes codes) {
            this.factors = java.util.Objects.requireNonNull(store, "store");
            this.codes = codes;
            return this;
        }

        /** Sends sign-in codes by email or SMS. Without one, those methods aren't offered. */
        public Builder codeSender(CodeSender sender) {
            this.codeSender = sender;
            return this;
        }

        /** The name authenticator apps show next to the account, such as the product's name. */
        public Builder issuer(String issuer) {
            if (issuer == null || issuer.isBlank() || issuer.contains(":")) {
                throw new IllegalArgumentException("marlin.accounts.second-factor.issuer must be a name without a colon,"
                    + " such as Acme, which authenticator apps show next to the account.");
            }
            this.issuer = issuer;
            return this;
        }

        /** Cookie sessions: enables {@link Accounts#signIn(Context, String, String)}, and signing out everywhere ends them. */
        public Builder sessions(Sessions sessions) {
            this.sessions = sessions;
            return this;
        }

        /**
         * Reads {@code auth.jwt-secret}, {@code auth.audience} and {@code auth.issuer} (the values the
         * app's JwtAuthenticator checks) and, optionally, {@code marlin.accounts.access-token-ttl},
         * {@code .refresh-token-ttl}, {@code .lockout-after}, {@code .lockout-for},
         * {@code .min-password-length} and the Argon2id settings {@code .argon2.memory-kib},
         * {@code .argon2.iterations} and {@code .argon2.parallelism}.
         */
        public Builder fromConfig(Config config) {
            this.config = config;
            config.get("auth.jwt-secret").filter(s -> !s.isBlank()).ifPresent(this::secret);
            config.get("auth.audience").ifPresent(this::audience);
            config.get("auth.issuer").ifPresent(this::tokenIssuer);
            String p = "marlin.accounts.";
            accessTtl = config.getDuration(p + "access-token-ttl", accessTtl);
            refreshTtl = config.getDuration(p + "refresh-token-ttl", refreshTtl);
            lockoutAfter = config.get(p + "lockout-after").map(Integer::parseInt).orElse(lockoutAfter);
            lockoutFor = config.getDuration(p + "lockout-for", lockoutFor);
            minPasswordLength = config.get(p + "min-password-length").map(Integer::parseInt).orElse(minPasswordLength);
            issuer(config.get(p + "second-factor.issuer").or(() -> config.get("app.name")).orElse(issuer));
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
