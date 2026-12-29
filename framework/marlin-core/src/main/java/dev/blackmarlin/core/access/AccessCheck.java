package dev.blackmarlin.core.access;

import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.http.Middleware;
import dev.blackmarlin.core.http.Next;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Runs a route's {@link AccessRule} before its guards and handler: 401 when nobody is signed in,
 * 403 when the caller lacks a role, permission or group. The {@link AccessSource} decides what
 * the signed-in caller holds. Created by {@code MarlinApp.access(rule)} in
 * the generated wiring.
 */
public final class AccessCheck implements Middleware {

    private final AccessRule rule;
    private final Supplier<List<Authenticator>> authenticators;
    private final Supplier<AccessSource> source;
    private final String howToOpen;

    public AccessCheck(AccessRule rule, Supplier<List<Authenticator>> authenticators, Supplier<AccessSource> source) {
        this(rule, authenticators, source, "mark the route @Public");
    }

    /**
     * @param howToOpen how the route's author makes it public instead, for the startup error when
     *                  the app has no Authenticator, such as {@code "mark the route @Public"}
     */
    public AccessCheck(AccessRule rule, Supplier<List<Authenticator>> authenticators, Supplier<AccessSource> source,
                       String howToOpen) {
        this.rule = Objects.requireNonNull(rule);
        this.authenticators = authenticators;
        this.source = source;
        this.howToOpen = Objects.requireNonNull(howToOpen);
    }

    public AccessRule rule() {
        return rule;
    }

    /** How to make the route public instead, such as "mark the route @Public". */
    public String howToOpen() {
        return howToOpen;
    }

    @Override
    public void handle(Context ctx, Next next) throws Exception {
        Principal principal = signedIn(ctx);
        for (AccessRule.Requirement requirement : rule.requirements()) {
            if (!requirement.satisfiedBy(principal, source.get())) {
                throw denied(requirement.describe());
            }
        }
        if (rule.secondFactor() != null && !rule.secondFactor().satisfiedBy(principal, java.time.Instant.now())) {
            throw secondFactorNeeded(ctx, rule.secondFactor());
        }
        next.run();
    }

    /**
     * The 403 for a caller who lacks {@code what}, such as "role ADMIN", recorded as an
     * {@code access.denied} audit event. The generated wiring throws it when a {@link Rule} says no.
     */
    public static HttpStatusException denied(String what) {
        dev.blackmarlin.core.audit.Audit.denied("access.denied", null, java.util.Map.of("needs", what));
        return new HttpStatusException(403, "This route needs " + what + ".");
    }

    /**
     * The 401 for a caller without a recent enough second factor (RFC 9470), with a
     * {@code WWW-Authenticate} header clients can act on.
     */
    public static HttpStatusException secondFactorNeeded(Context ctx, AccessRule.SecondFactor needed) {
        ctx.header("WWW-Authenticate", "Bearer error=\"insufficient_user_authentication\", error_description=\"A second factor"
            + " is required\"" + (needed.within() == null ? "" : ", max_age=" + needed.within().toSeconds()));
        dev.blackmarlin.core.audit.Audit.denied("access.second-factor-needed", null,
            java.util.Map.of("needs", needed.describe()));
        return HttpStatusException.unauthorized("This route needs " + needed.describe() + ". Confirm a code from your"
            + " authenticator app (with marlin-accounts: POST /auth/step-up), then call it again.");
    }

    /**
     * Whether this rule lets {@code caller} in, without a request: their roles, permissions and
     * groups. The second factor's age isn't checked, nor guards that need a request.
     *
     * @param caller the signed-in caller, or null for nobody
     * @return whether the route would let them call it
     * @throws Exception when the access source fails
     */
    public boolean allows(Principal caller) throws Exception {
        if (caller == null) {
            return false;
        }
        for (AccessRule.Requirement requirement : rule.requirements()) {
            if (!requirement.satisfiedBy(caller, source.get())) {
                return false;
            }
        }
        return true;
    }

    /**
     * The caller of a request, signed in by the first of {@code authenticators} that knows them and
     * resolved by {@code source}, or empty for nobody. Remembered on the request, as routes do.
     *
     * <p>An authenticator that refuses the request's credential with 401 doesn't stop the others:
     * a bearer token one doesn't know may be another's, such as a Firebase ID token beside the
     * app's own tokens. When none signs the caller in, the refusal is thrown; when several refused,
     * one 401 says what each found wrong.
     *
     * @throws Exception when an authenticator or the access source fails
     */
    public static Optional<Principal> caller(Context ctx, List<Authenticator> authenticators, AccessSource source) throws Exception {
        Optional<Principal> known = Principal.current(ctx);
        if (known.isPresent()) {
            return known;
        }
        List<HttpStatusException> refused = new java.util.ArrayList<>();
        for (Authenticator authenticator : authenticators) {
            Optional<Principal> found;
            try {
                found = authenticator.authenticate(ctx);
            } catch (HttpStatusException e) {
                if (e.status() != 401) {
                    throw e;
                }
                refused.add(e);
                continue;
            }
            if (found.isPresent()) {
                Principal resolved = source.resolve(found.get());
                if (resolved == null || !resolved.subject().equals(found.get().subject())) {
                    throw new IllegalStateException(source.getClass().getName() + ".resolve must return the caller"
                        + " with the same subject (" + found.get().subject() + "), with the roles and permissions it grants.");
                }
                ctx.attribute(Principal.ATTRIBUTE, resolved);
                ctx.attribute(Context.SUBJECT, resolved.subject());
                return Optional.of(resolved);
            }
        }
        if (refused.size() == 1) {
            throw refused.getFirst();
        }
        if (!refused.isEmpty()) {
            throw HttpStatusException.unauthorized(refused.stream().map(Throwable::getMessage).distinct()
                .collect(Collectors.joining(" ")));
        }
        return Optional.empty();
    }

    private Principal signedIn(Context ctx) throws Exception {
        Optional<Principal> found = caller(ctx, authenticators.get(), source.get());
        if (found.isPresent()) {
            return found.get();
        }
        List<Authenticator> all = authenticators.get();
        String challenges = all.stream().map(Authenticator::challenge).filter(Objects::nonNull).distinct()
            .collect(Collectors.joining(", "));
        if (!challenges.isEmpty()) {
            ctx.header("WWW-Authenticate", challenges);
        }
        List<String> ways = all.stream().map(Authenticator::hint).filter(Objects::nonNull).distinct().toList();
        throw HttpStatusException.unauthorized("Sign in first: " + listed(ways) + ".");
    }

    /** "a", "a or b", "a, b or c": each way to sign in, as a sentence. */
    static String listed(List<String> ways) {
        if (ways.isEmpty()) {
            return "send credentials";
        }
        if (ways.size() == 1) {
            return ways.getFirst();
        }
        return String.join(", ", ways.subList(0, ways.size() - 1)) + " or " + ways.getLast();
    }
}
