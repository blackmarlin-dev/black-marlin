package dev.blackmarlin.firebase;

import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.json.Json;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Firebase Authentication's users, from {@link FirebaseAuth#users()}: a small client for the calls
 * a backend needs, not the whole admin API.
 *
 * <pre>{@code
 * users.setClaims(uid, Map.of("roles", List.of("admin")));   // in the next ID token
 * users.revokeTokens(uid);                                   // signed out everywhere
 * users.disable(uid);
 * }</pre>
 */
public final class FirebaseUsers {

    /** A user as Firebase keeps them. */
    public record User(String uid, String email, boolean emailVerified, String displayName, String phoneNumber,
                       String photoUrl, boolean disabled, Map<String, Object> customClaims, Instant tokensValidAfter,
                       Instant createdAt, Instant lastSignInAt, List<String> providers) {
    }

    /** Firebase refused the call (HTTP 400), with its code such as {@code USER_NOT_FOUND}. */
    static final class Refused extends RuntimeException {
        final String code;

        Refused(String code) {
            super(code, null, false, false);
            this.code = code;
        }
    }

    /** What {@link FirebaseAuthenticator}'s {@code check-revoked} needs, kept for a short time. */
    record Status(boolean exists, boolean disabled, Instant tokensValidAfter, Instant checkedAt) {
    }

    private final FirebaseAuth.Backend backend;
    private final Clock clock;
    private final FirebaseActivity activity;
    private final Map<String, Status> statuses = new ConcurrentHashMap<>();

    FirebaseUsers(FirebaseAuth.Backend backend, Clock clock, FirebaseActivity activity) {
        this.backend = backend;
        this.clock = clock;
        this.activity = activity;
    }

    FirebaseActivity activity() {
        return activity;
    }

    /** The user with this uid, or empty when there's none. */
    public Optional<User> get(String uid) {
        Map<String, Object> answer = backend.call("accounts:lookup", Map.of("localId", List.of(uid)));
        if (!(answer.get("users") instanceof List<?> found) || found.isEmpty() || !(found.getFirst() instanceof Map<?, ?> user)) {
            statuses.put(uid, new Status(false, false, null, clock.instant()));
            return Optional.empty();
        }
        User read = user(user);
        statuses.put(uid, new Status(true, read.disabled(), read.tokensValidAfter(), clock.instant()));
        return Optional.of(read);
    }

    /** Stops the user signing in, and their tokens from working where {@code check-revoked} is on. */
    public void disable(String uid) {
        update(uid, Map.of("disableUser", true), "disable");
    }

    public void enable(String uid) {
        update(uid, Map.of("disableUser", false), "enable");
    }

    /** Deletes the user; false when there was none. */
    public boolean delete(String uid) {
        try {
            backend.call("accounts:delete", Map.of("localId", uid));
        } catch (Refused e) {
            if (e.code.startsWith("USER_NOT_FOUND")) {
                return false;
            }
            throw refused(e, uid);
        } finally {
            statuses.remove(uid);
        }
        activity.ok("user-delete", uid);
        return true;
    }

    /**
     * Ends every session the user has: their refresh tokens stop working, and ID tokens and session
     * cookies issued before now are refused where {@code check-revoked} is on.
     */
    public void revokeTokens(String uid) {
        update(uid, Map.of("validSince", String.valueOf(clock.instant().getEpochSecond())), "revoke");
    }

    /**
     * Replaces the user's custom claims; they're in the ID tokens Firebase issues from now on
     * (the client gets one at once with {@code getIdToken(true)}). An empty map clears them.
     */
    public void setClaims(String uid, Map<String, Object> claims) {
        FirebaseAuth.checkClaims(claims, "A user");
        update(uid, Map.of("customAttributes", Json.write(claims)), "claims");
    }

    /** Sets these claims and keeps the user's others; a null value removes that claim. */
    public void mergeClaims(String uid, Map<String, Object> changes) {
        User user = get(uid).orElseThrow(() -> noSuchUser(uid));
        Map<String, Object> claims = new LinkedHashMap<>(user.customClaims());
        changes.forEach((name, value) -> {
            if (value == null) {
                claims.remove(name);
            } else {
                claims.put(name, value);
            }
        });
        setClaims(uid, claims);
    }

    /** The user's status for {@code check-revoked}, read again when older than {@code maxAge}. */
    Status status(String uid, Duration maxAge) {
        Status known = statuses.get(uid);
        if (known != null && known.checkedAt().plus(maxAge).isAfter(clock.instant())) {
            return known;
        }
        get(uid);
        return statuses.get(uid);
    }

    private void update(String uid, Map<String, Object> change, String kind) {
        Map<String, Object> body = new LinkedHashMap<>(change);
        body.put("localId", uid);
        try {
            backend.call("accounts:update", body);
        } catch (Refused e) {
            throw refused(e, uid);
        } finally {
            statuses.remove(uid);
        }
        activity.ok("user-" + kind, uid);
    }

    private HttpStatusException refused(Refused e, String uid) {
        if (e.code.startsWith("USER_NOT_FOUND")) {
            return noSuchUser(uid);
        }
        return new HttpStatusException(400, "Firebase refused the change to user " + uid + ": " + e.code + ".");
    }

    private static HttpStatusException noSuchUser(String uid) {
        return new HttpStatusException(404, "Firebase has no user " + uid + ". Check the uid: it's the ID token's sub.");
    }

    private static User user(Map<?, ?> user) {
        Map<String, Object> claims = Map.of();
        if (user.get("customAttributes") instanceof String json && !json.isBlank()
            && Json.parse(json) instanceof Map<?, ?> parsed) {
            @SuppressWarnings("unchecked")
            Map<String, Object> read = (Map<String, Object>) parsed;
            claims = Map.copyOf(read);
        }
        List<String> providers = new ArrayList<>();
        if (user.get("providerUserInfo") instanceof List<?> infos) {
            for (Object info : infos) {
                if (info instanceof Map<?, ?> p && p.get("providerId") instanceof String id) {
                    providers.add(id);
                }
            }
        }
        return new User(String.valueOf(user.get("localId")), text(user, "email"), Boolean.TRUE.equals(user.get("emailVerified")),
            text(user, "displayName"), text(user, "phoneNumber"), text(user, "photoUrl"), Boolean.TRUE.equals(user.get("disabled")),
            claims, instant(user.get("validSince"), false), instant(user.get("createdAt"), true),
            instant(user.get("lastLoginAt"), true), List.copyOf(providers));
    }

    private static String text(Map<?, ?> user, String name) {
        return user.get(name) instanceof String s ? s : null;
    }

    /** Firebase sends times as strings: seconds for validSince, milliseconds for the others. */
    private static Instant instant(Object value, boolean millis) {
        if (value == null) {
            return null;
        }
        try {
            long n = Long.parseLong(value.toString());
            return millis ? Instant.ofEpochMilli(n) : Instant.ofEpochSecond(n);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
