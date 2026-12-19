package dev.blackmarlin.oauth2;

import dev.blackmarlin.accounts.Account;
import dev.blackmarlin.accounts.Accounts;
import dev.blackmarlin.core.audit.Audit;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigChange;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.Cookie;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.security.OneTimeCodeStore;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Sign-in with identity providers for marlin-accounts apps: the authorization code flow with
 * PKCE, {@code state} and {@code nonce}, then an ordinary marlin-accounts sign-in.
 *
 * <ol>
 *   <li>{@link #start} answers the browser's {@code GET /auth/oauth2/{provider}} with the
 *       provider's sign-in page. The flow's secrets ride in a short-lived encrypted cookie, so
 *       any instance can take the callback.
 *   <li>{@link #callback} checks {@code state}, exchanges the code, checks the ID token, and finds
 *       the account linked to that identity, creating one with no password the first time. An
 *       existing account is never linked by its email alone: the user signs in with the
 *       password and links the provider from the account ({@link #linkUrl}).
 *   <li>A browser gets the session cookie and lands on the return address. Apps on another
 *       origin, and mobile apps, ask for {@code mode=code}: they land with a one-time
 *       {@code ?code=}, which {@link #exchange} turns into tokens, so tokens never appear in a URL.
 *       Accounts with a second factor get the challenge of {@link Accounts#completeSignIn}
 *       instead ({@code ?second_factor=} in session mode).
 * </ol>
 *
 * Failures land on the return address with {@code ?error=}: {@code access_denied} (the user
 * declined), {@code account_exists} (sign in with the password, then link the provider),
 * {@code no_verified_email}, {@code no_account} (sign-up through providers is off),
 * {@code identity_taken} (linked to another account), {@code already_linked} (the account has
 * another identity at that provider), {@code locked}, or {@code sign_in_failed}.
 */
public final class OAuth2SignIn {

    /** What the browser gets back at the end. */
    public enum Mode {
        /** A session cookie: for pages served by this API's site. */
        SESSION,
        /** A one-time {@code ?code=} to exchange for tokens: for apps on another origin and mobile apps. */
        CODE
    }

    /** An identity linked to the signed-in account, as shown to its owner. */
    public record Linked(String provider, String email, Instant linkedAt) {
    }

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.oauth2");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder URL = Base64.getUrlEncoder().withoutPadding();
    private static final Duration FLOW_TTL = Duration.ofMinutes(10);
    private static final Duration EXCHANGE_TTL = Duration.ofSeconds(60);
    private static final Duration LINK_TTL = Duration.ofMinutes(5);
    private static final String EXCHANGE = "oauth2-exchange";
    private static final String LINK = "oauth2-link";
    private static final byte[] AAD = "marlin-oauth2 state".getBytes(StandardCharsets.UTF_8);

    /** The flow's secrets, kept in the encrypted cookie between start and callback. */
    private record State(String provider, String state, String verifier, String nonce, String returnTo, Mode mode,
                         String linkAccount, long expiresAt) {
    }

    /** A failure that sends the browser back with {@code ?error=}. */
    private static final class Refused extends RuntimeException {
        final String code;

        Refused(String code, String reason) {
            super(reason, null, false, false);
            this.code = code;
        }
    }

    private final Accounts accounts;
    private final ExternalIdentityStore identities;
    private final OneTimeCodeStore codes;
    private final Map<String, OAuth2Provider> providers;
    private final String baseUrl;
    private final String callbackPath;
    private final String startPath;
    private final String redirectTo;
    private final List<String> allowedRedirects;
    private final Mode defaultMode;
    private final boolean signUp;
    private final String cookieName;
    private final boolean secureCookie;
    private final Clock clock;
    private volatile SecretKeySpec cookieKey;

    private OAuth2SignIn(Builder b) {
        this.accounts = b.accounts;
        this.identities = b.identities;
        this.codes = b.codes;
        this.providers = new TreeMap<>(b.providers);
        this.baseUrl = b.baseUrl.endsWith("/") ? b.baseUrl.substring(0, b.baseUrl.length() - 1) : b.baseUrl;
        this.callbackPath = b.callbackPath;
        this.startPath = b.startPath;
        this.redirectTo = b.redirectTo;
        this.allowedRedirects = List.copyOf(b.allowedRedirects);
        this.defaultMode = b.mode;
        this.signUp = b.signUp;
        this.secureCookie = b.secureCookie;
        this.cookieName = secureCookie ? "__Host-oauth2" : "oauth2";
        this.clock = b.clock;
        this.cookieKey = keyFrom(b.secret);
    }

    public static Builder builder(Accounts accounts, ExternalIdentityStore identities, OneTimeCodeStore codes) {
        return new Builder(accounts, identities, codes);
    }

    /** The providers users can sign in with, by name. */
    public List<String> providers() {
        return List.copyOf(providers.keySet());
    }

    // ------------------------------------------------------------------ the flow

    /**
     * Starts a sign-in: sets the flow cookie and returns the provider's sign-in page to redirect
     * to. Reads {@code return_to} (checked against the allowed addresses), {@code mode}
     * ({@code session} or {@code code}) and {@code link} (a ticket from {@link #linkUrl}) from
     * the query.
     *
     * @throws HttpStatusException 404 for an unknown provider, 400 for a return address that isn't
     *                             allowed or a used link ticket
     */
    public String start(Context ctx, String providerName) {
        OAuth2Provider provider = provider(providerName);
        String returnTo = ctx.query("return_to").filter(v -> !v.isBlank()).orElse(redirectTo);
        if (!allowed(returnTo)) {
            throw HttpStatusException.badRequest("return_to " + returnTo + " isn't an allowed address. Add it to"
                + " marlin.oauth2.allowed-redirects, or leave return_to out to land on marlin.oauth2.redirect-to.");
        }
        Mode mode = ctx.query("mode").map(OAuth2SignIn::mode).orElse(defaultMode);
        String linkAccount = null;
        Optional<String> ticket = ctx.query("link").filter(v -> !v.isBlank());
        if (ticket.isPresent()) {
            linkAccount = take(LINK, ticket.get()).orElseThrow(() -> HttpStatusException.badRequest("This link is used or"
                + " expired. Ask for a new one from the account (POST /auth/me/identities/" + providerName + ")."));
        }
        String verifier = random(32);
        State state = new State(provider.name(), random(24), verifier, random(16), returnTo, mode, linkAccount,
            clock.instant().plus(FLOW_TTL).getEpochSecond());
        ctx.cookie(Cookie.of(cookieName, seal(state)).secure(secureCookie).maxAge(FLOW_TTL));
        return provider.authorizationUrl(redirectUri(provider.name()), state.state(), challenge(verifier), state.nonce());
    }

    /**
     * Finishes a sign-in at {@code GET /auth/oauth2/{provider}/callback} and returns where to
     * redirect the browser: the return address, with {@code ?code=}, {@code ?second_factor=},
     * {@code ?linked=} or {@code ?error=} as the case may be. Never throws for the provider's or
     * the user's mistakes, so the browser always lands somewhere that can explain them.
     */
    public String callback(Context ctx, String providerName) {
        Optional<State> found = ctx.cookie(cookieName).flatMap(this::open);
        ctx.cookie(Cookie.expired(cookieName).secure(secureCookie));
        if (found.isEmpty()) {
            return refused(redirectTo, providerName, new Refused("sign_in_failed", "no-flow-cookie"));
        }
        State state = found.get();
        try {
            return finish(ctx, providerName, state);
        } catch (Refused r) {
            return refused(state.returnTo(), providerName, r);
        } catch (HttpStatusException e) {
            String code = e.status() == 429 ? "locked" : "sign_in_failed";
            return refused(state.returnTo(), providerName, new Refused(code, e.getMessage()));
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "Sign-in with " + providerName + " failed: " + e.getMessage(), e);
            return refused(state.returnTo(), providerName, new Refused("sign_in_failed", "provider-error"));
        }
    }

    private String finish(Context ctx, String providerName, State state) {
        if (!state.provider().equals(providerName) || clock.instant().getEpochSecond() > state.expiresAt()) {
            throw new Refused("sign_in_failed", "flow-mismatch");
        }
        Optional<String> error = ctx.query("error");
        if (error.isPresent()) {
            throw new Refused(error.get().equals("access_denied") ? "access_denied" : "sign_in_failed",
                "provider-error:" + error.get());
        }
        String sent = ctx.query("state").orElse("");
        if (!MessageDigest.isEqual(sent.getBytes(StandardCharsets.UTF_8), state.state().getBytes(StandardCharsets.UTF_8))) {
            throw new Refused("sign_in_failed", "state-mismatch");
        }
        String code = ctx.query("code").filter(v -> !v.isBlank()).orElseThrow(() -> new Refused("sign_in_failed", "no-code"));
        OAuth2Provider provider = provider(providerName);
        ProviderIdentity identity = provider.identify(code, redirectUri(providerName), state.verifier(), state.nonce());
        Optional<ExternalIdentity> linked = identities.find(providerName, identity.subject());

        if (state.linkAccount() != null) {
            if (linked.isPresent()) {
                if (!linked.get().accountId().equals(state.linkAccount())) {
                    throw new Refused("identity_taken", "identity-taken");
                }
            } else if (!identities.link(new ExternalIdentity(providerName, identity.subject(), state.linkAccount(),
                identity.verifiedEmail(), clock.instant()))) {
                throw new Refused("already_linked", "already-linked");
            }
            Audit.success("account.identity-linked", state.linkAccount(), Map.of("provider", providerName));
            return withParams(state.returnTo(), Map.of("linked", providerName));
        }

        Account account = linked.isPresent() ? accounts.find(linked.get().accountId()) : signUp(providerName, identity);
        if (state.mode() == Mode.CODE) {
            String exchange = random(32);
            Instant now = clock.instant();
            codes.save(new OneTimeCodeStore.Stored(EXCHANGE, sha256(exchange), account.id() + " " + providerName, now,
                now.plus(EXCHANGE_TTL), 0));
            return withParams(state.returnTo(), Map.of("code", exchange));
        }
        return switch (accounts.signInVia(ctx, account, providerName)) {
            case Accounts.SessionStarted started -> state.returnTo();
            case Accounts.SecondFactorRequired required -> withParams(state.returnTo(), Map.of(
                "second_factor", required.challenge(), "methods", String.join(",", required.methods())));
        };
    }

    /** A first sign-in: a new account without a password, unless the email is taken. */
    private Account signUp(String providerName, ProviderIdentity identity) {
        String email = identity.verifiedEmail();
        if (email == null) {
            throw new Refused("no_verified_email", "no-verified-email");
        }
        if (!signUp) {
            throw new Refused("no_account", "sign-up-off");
        }
        if (accounts.findByEmail(email).isPresent()) {
            throw new Refused("account_exists", "email-has-account");
        }
        Account account;
        try {
            account = accounts.registerWithoutPassword(email);
        } catch (HttpStatusException e) {
            throw new Refused("account_exists", "email-has-account");    // registered a moment ago
        }
        if (!identities.link(new ExternalIdentity(providerName, identity.subject(), account.id(), email, clock.instant()))) {
            throw new Refused("identity_taken", "identity-taken");      // the same identity, signing in twice at once
        }
        Audit.success("account.identity-linked", account.id(), Map.of("provider", providerName));
        return account;
    }

    private String refused(String returnTo, String providerName, Refused r) {
        Audit.failure("oauth2.sign-in", null, Map.of("provider", providerName, "reason", r.getMessage()));
        return withParams(returnTo, Map.of("error", r.code));
    }

    /**
     * Exchanges the one-time code of {@link Mode#CODE} for tokens, or the second-factor challenge.
     * Each code works once, for a minute.
     *
     * @throws HttpStatusException 400 for an unknown, used or expired code
     */
    public Accounts.TokenSignIn exchange(String code) {
        String held = take(EXCHANGE, code == null ? "" : code).orElseThrow(() -> HttpStatusException.badRequest(
            "This sign-in code is unknown, used or expired. Start the sign-in again."));
        int space = held.indexOf(' ');
        return accounts.signInVia(accounts.find(held.substring(0, space)), held.substring(space + 1));
    }

    // ------------------------------------------------------------------ linking

    /**
     * An address on this API that links the provider to the account: open it in the browser
     * (or a system browser, from a mobile app) within five minutes. It works once.
     *
     * @param returnTo where to land afterwards, or null for {@code marlin.oauth2.redirect-to}
     */
    public String linkUrl(String accountId, String providerName, String returnTo) {
        provider(providerName);
        accounts.find(accountId);
        if (returnTo != null && !allowed(returnTo)) {
            throw HttpStatusException.badRequest("returnTo " + returnTo + " isn't an allowed address. Add it to"
                + " marlin.oauth2.allowed-redirects.");
        }
        String ticket = random(32);
        Instant now = clock.instant();
        codes.save(new OneTimeCodeStore.Stored(LINK, sha256(ticket), accountId, now, now.plus(LINK_TTL), 0));
        Map<String, String> params = new LinkedHashMap<>();
        params.put("link", ticket);
        if (returnTo != null) {
            params.put("return_to", returnTo);
        }
        return withParams(baseUrl + startPath.replace("{provider}", providerName), params);
    }

    /** The account's linked identities, oldest first. */
    public List<Linked> identities(String accountId) {
        return identities.forAccount(accountId).stream().map(i -> new Linked(i.provider(), i.email(), i.linkedAt())).toList();
    }

    /**
     * Unlinks the account's identity at the provider.
     *
     * @throws HttpStatusException 404 when none is linked, 409 when it's the only way into an
     *                             account without a password
     */
    public void unlink(String accountId, String providerName) {
        Account account = accounts.find(accountId);
        List<ExternalIdentity> linked = identities.forAccount(accountId);
        if (linked.stream().noneMatch(i -> i.provider().equals(providerName))) {
            throw HttpStatusException.notFound("This account has no " + providerName + " sign-in to remove.");
        }
        if (linked.size() == 1 && !accounts.hasPassword(account)) {
            throw HttpStatusException.conflict("Signing in with " + providerName + " is the only way into this account."
                + " Set a password or link another provider first.");
        }
        identities.unlink(accountId, providerName);
        Audit.success("account.identity-unlinked", accountId, Map.of("provider", providerName));
    }

    // ------------------------------------------------------------------ helpers

    private OAuth2Provider provider(String name) {
        OAuth2Provider provider = providers.get(name);
        if (provider == null) {
            throw HttpStatusException.notFound("There's no sign-in with " + name + ". "
                + (providers.isEmpty() ? "Set marlin.oauth2.providers." + name + ".client-id to add it."
                : "Use " + String.join(", ", providers.keySet()) + ", or set marlin.oauth2.providers." + name + ".client-id."));
        }
        return provider;
    }

    private String redirectUri(String providerName) {
        return baseUrl + callbackPath.replace("{provider}", providerName);
    }

    private static Mode mode(String value) {
        return switch (value.strip().toLowerCase(Locale.ROOT)) {
            case "session" -> Mode.SESSION;
            case "code" -> Mode.CODE;
            default -> throw HttpStatusException.badRequest("mode is '" + value + "'. Use session for a session cookie, or"
                + " code for a one-time code to exchange for tokens.");
        };
    }

    /**
     * Whether the browser may be sent to {@code target}: a path on this site, or an address under
     * {@code redirect-to} or one of {@code allowed-redirects} (same scheme, host and port, and a
     * path under theirs), so the flow can't send users to any site.
     */
    boolean allowed(String target) {
        if (target == null || target.isBlank() || target.chars().anyMatch(c -> c < 0x21 || c == '\\' || c == 0x7f)) {
            return false;
        }
        if (target.startsWith("/")) {
            return !target.startsWith("//");
        }
        URI t;
        try {
            t = new URI(target).normalize();
        } catch (URISyntaxException e) {
            return false;
        }
        if (t.getScheme() == null || t.getRawUserInfo() != null) {
            return false;
        }
        List<String> entries = new ArrayList<>(allowedRedirects);
        entries.add(redirectTo);
        for (String entry : entries) {
            if (entry.startsWith("/")) {
                continue;
            }
            URI e = URI.create(entry).normalize();
            if (!t.getScheme().equalsIgnoreCase(e.getScheme()) || !Objects.equals(lower(t.getRawAuthority()), lower(e.getRawAuthority()))) {
                continue;
            }
            String ep = Objects.requireNonNullElse(e.getRawPath(), "");
            String tp = Objects.requireNonNullElse(t.getRawPath(), "");
            if (tp.contains("/../") || tp.endsWith("/..")) {
                return false;
            }
            if (ep.isEmpty() || ep.equals("/") || tp.equals(ep) || tp.startsWith(ep.endsWith("/") ? ep : ep + "/")) {
                return true;
            }
        }
        return false;
    }

    private static String lower(String s) {
        return s == null ? null : s.toLowerCase(Locale.ROOT);
    }

    static String withParams(String url, Map<String, String> params) {
        int hash = url.indexOf('#');
        String base = hash < 0 ? url : url.substring(0, hash);
        StringBuilder b = new StringBuilder(base);
        char separator = base.contains("?") ? '&' : '?';
        for (Map.Entry<String, String> p : new TreeMap<>(params).entrySet()) {
            b.append(separator).append(p.getKey()).append('=').append(URLEncoder.encode(p.getValue(), StandardCharsets.UTF_8));
            separator = '&';
        }
        return hash < 0 ? b.toString() : b + url.substring(hash);
    }

    /** Takes a one-time secret: its stored value, if it's live, deleting it so it works once. */
    private Optional<String> take(String purpose, String secret) {
        String subject = sha256(secret);
        Optional<OneTimeCodeStore.Stored> stored = codes.find(purpose, subject);
        if (stored.isEmpty() || !clock.instant().isBefore(stored.get().expiresAt())
            || !codes.consume(purpose, subject, stored.get().hash())) {
            return Optional.empty();
        }
        return Optional.of(stored.get().hash());
    }

    private static String random(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return URL.encodeToString(b);
    }

    private static String challenge(String verifier) {
        try {
            return URL.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ the flow cookie

    /** The cookie key, derived from auth.jwt-secret so there's no other secret to set. */
    private static SecretKeySpec keyFrom(String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return new SecretKeySpec(mac.doFinal("marlin-oauth2 state cookie".getBytes(StandardCharsets.UTF_8)), "AES");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private String seal(State s) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("p", s.provider());
        fields.put("s", s.state());
        fields.put("v", s.verifier());
        fields.put("n", s.nonce());
        fields.put("r", s.returnTo());
        fields.put("m", s.mode().name());
        if (s.linkAccount() != null) {
            fields.put("l", s.linkAccount());
        }
        fields.put("e", s.expiresAt());
        try {
            byte[] iv = new byte[12];
            RANDOM.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, cookieKey, new GCMParameterSpec(128, iv));
            cipher.updateAAD(AAD);
            byte[] sealed = cipher.doFinal(Json.writeBytes(fields));
            return URL.encodeToString(ByteBuffer.allocate(iv.length + sealed.length).put(iv).put(sealed).array());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Encrypting the sign-in cookie failed: " + e.getMessage(), e);
        }
    }

    private Optional<State> open(String value) {
        try {
            byte[] bytes = Base64.getUrlDecoder().decode(value);
            if (bytes.length < 12 + 16) {
                return Optional.empty();
            }
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, cookieKey, new GCMParameterSpec(128, bytes, 0, 12));
            cipher.updateAAD(AAD);
            Map<?, ?> f = Json.read(cipher.doFinal(bytes, 12, bytes.length - 12), Map.class);
            return Optional.of(new State((String) f.get("p"), (String) f.get("s"), (String) f.get("v"), (String) f.get("n"),
                (String) f.get("r"), Mode.valueOf((String) f.get("m")), (String) f.get("l"), ((Number) f.get("e")).longValue()));
        } catch (GeneralSecurityException | IllegalArgumentException | ClassCastException | NullPointerException e) {
            return Optional.empty();      // tampered with, or sealed with a rotated secret
        }
    }

    public static final class Builder {
        private final Accounts accounts;
        private final ExternalIdentityStore identities;
        private final OneTimeCodeStore codes;
        private final Map<String, OAuth2Provider> providers = new LinkedHashMap<>();
        private String baseUrl;
        private String callbackPath = "/auth/oauth2/{provider}/callback";
        private String startPath = "/auth/oauth2/{provider}";
        private String redirectTo = "/";
        private final List<String> allowedRedirects = new ArrayList<>();
        private Mode mode = Mode.SESSION;
        private boolean signUp = true;
        private boolean secureCookie = true;
        private String secret;
        private Clock clock = Clock.systemUTC();
        private Config config;

        private Builder(Accounts accounts, ExternalIdentityStore identities, OneTimeCodeStore codes) {
            this.accounts = Objects.requireNonNull(accounts, "accounts");
            this.identities = Objects.requireNonNull(identities, "identities");
            this.codes = Objects.requireNonNull(codes, "codes");
        }

        public Builder provider(OAuth2Provider provider) {
            providers.put(provider.name(), provider);
            return this;
        }

        /** This API's public address, such as {@code https://api.acme.dev}: providers send users back under it. */
        public Builder baseUrl(String url) {
            this.baseUrl = url;
            return this;
        }

        /** Where the callback route is. Default {@code /auth/oauth2/{provider}/callback}. */
        public Builder callbackPath(String path) {
            this.callbackPath = path;
            return this;
        }

        /** Where the start route is, for link addresses. Default {@code /auth/oauth2/{provider}}. */
        public Builder startPath(String path) {
            this.startPath = path;
            return this;
        }

        /** Where the browser lands when the start didn't say. Default {@code /}. */
        public Builder redirectTo(String url) {
            this.redirectTo = url;
            return this;
        }

        /** Another address, or address prefix, a start may ask to land on ({@code return_to}). */
        public Builder allowRedirect(String url) {
            this.allowedRedirects.add(url);
            return this;
        }

        /** What starts that don't say get. Default {@link Mode#SESSION}. */
        public Builder mode(Mode mode) {
            this.mode = Objects.requireNonNull(mode);
            return this;
        }

        /** Whether a first sign-in creates an account. Default true; false lets in linked identities only. */
        public Builder signUp(boolean signUp) {
            this.signUp = signUp;
            return this;
        }

        /** Send the flow cookie over HTTPS only. Default true; browsers treat http://localhost as secure. */
        public Builder secureCookie(boolean secure) {
            this.secureCookie = secure;
            return this;
        }

        /** The secret the flow cookie's key comes from: auth.jwt-secret. */
        public Builder secret(String secret) {
            this.secret = secret;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock);
            return this;
        }

        /**
         * Reads the providers under {@code marlin.oauth2.providers} that have a client-id,
         * {@code marlin.oauth2.base-url}, {@code redirect-to}, {@code allowed-redirects},
         * {@code mode}, {@code sign-up}, {@code callback-path}, {@code start-path},
         * {@code marlin.sessions.secure} and {@code auth.jwt-secret}, which may rotate.
         */
        public Builder fromConfig(Config config) {
            this.config = config;
            String p = "marlin.oauth2.";
            config.keys().stream().filter(k -> k.startsWith(p + "providers.") && k.endsWith(".client-id"))
                .map(k -> k.substring((p + "providers.").length(), k.length() - ".client-id".length()))
                .filter(name -> !name.contains(".") && config.get(p + "providers." + name + ".client-id").filter(v -> !v.isBlank()).isPresent())
                .forEach(name -> provider(OAuth2Provider.fromConfig(config, name)));
            config.get(p + "base-url").filter(v -> !v.isBlank()).ifPresent(this::baseUrl);
            config.get(p + "redirect-to").filter(v -> !v.isBlank()).ifPresent(this::redirectTo);
            config.get(p + "callback-path").filter(v -> !v.isBlank()).ifPresent(this::callbackPath);
            config.get(p + "start-path").filter(v -> !v.isBlank()).ifPresent(this::startPath);
            config.getList(p + "allowed-redirects").stream().map(String::strip).filter(v -> !v.isEmpty()).forEach(this::allowRedirect);
            config.get(p + "mode").filter(v -> !v.isBlank()).ifPresent(v -> {
                try {
                    mode(OAuth2SignIn.mode(v));
                } catch (HttpStatusException e) {
                    throw new ConfigException(p + "mode is '" + v + "'. Use session or code.");
                }
            });
            signUp = config.getBoolean(p + "sign-up", signUp);
            secureCookie = config.getBoolean("marlin.sessions.secure", secureCookie);
            config.get("auth.jwt-secret").filter(v -> !v.isBlank()).ifPresent(this::secret);
            return this;
        }

        public OAuth2SignIn build() {
            if (baseUrl == null || !baseUrl.matches("https?://[^/?#]+(/[^?#]*)?")) {
                throw new IllegalStateException("marlin.oauth2.base-url is " + (baseUrl == null ? "not set" : "'" + baseUrl + "'")
                    + ". Set it to this API's public address, such as https://api.acme.dev, and register "
                    + "<base-url>" + callbackPath + " as the redirect URI at each provider.");
            }
            if (secret == null || secret.length() < 32) {
                throw new IllegalStateException("OAuth2SignIn encrypts its sign-in cookie with a key from auth.jwt-secret, which"
                    + " needs at least 32 characters. Set JWT_SECRET in .env.");
            }
            for (String target : redirectTo.startsWith("/") ? List.<String>of() : List.of(redirectTo)) {
                if (!target.matches("[a-zA-Z][a-zA-Z0-9+.-]*:.+")) {
                    throw new IllegalStateException("marlin.oauth2.redirect-to is '" + target + "'. Use a path on this site,"
                        + " such as /signed-in, or a full address, such as https://app.acme.dev/signed-in.");
                }
            }
            for (String entry : allowedRedirects) {
                if (!entry.startsWith("/") && !entry.matches("[a-zA-Z][a-zA-Z0-9+.-]*:.+")) {
                    throw new IllegalStateException("marlin.oauth2.allowed-redirects has '" + entry + "'. Use full addresses,"
                        + " such as https://app.acme.dev/ or com.acme.app:/oauth for a mobile app.");
                }
            }
            OAuth2SignIn signIn = new OAuth2SignIn(this);
            if (config != null) {
                config.watch(List.of("auth.jwt-secret"), new ConfigChange() {
                    @Override
                    public void apply(Config fresh) {
                        fresh.get("auth.jwt-secret").filter(v -> v.length() >= 32).ifPresent(s -> signIn.cookieKey = keyFrom(s));
                    }
                });
            }
            return signIn;
        }
    }
}
