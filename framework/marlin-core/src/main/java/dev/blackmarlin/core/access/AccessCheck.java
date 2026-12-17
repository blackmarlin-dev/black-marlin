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
 * 403 when the caller lacks a role or permission. Created by {@code MarlinApp.access(rule)} in
 * the generated wiring.
 */
public final class AccessCheck implements Middleware {

    private final AccessRule rule;
    private final Supplier<List<Authenticator>> authenticators;

    public AccessCheck(AccessRule rule, Supplier<List<Authenticator>> authenticators) {
        this.rule = Objects.requireNonNull(rule);
        this.authenticators = authenticators;
    }

    public AccessRule rule() {
        return rule;
    }

    @Override
    public void handle(Context ctx, Next next) throws Exception {
        Principal principal = signedIn(ctx);
        for (AccessRule.Requirement requirement : rule.requirements()) {
            if (!requirement.satisfiedBy(principal)) {
                throw new HttpStatusException(403, "This route needs " + requirement.describe() + ".");
            }
        }
        next.run();
    }

    private Principal signedIn(Context ctx) throws Exception {
        Optional<Principal> known = Principal.current(ctx);
        if (known.isPresent()) {
            return known.get();
        }
        List<Authenticator> all = authenticators.get();
        for (Authenticator authenticator : all) {
            Optional<Principal> found = authenticator.authenticate(ctx);
            if (found.isPresent()) {
                ctx.attribute(Principal.ATTRIBUTE, found.get());
                ctx.attribute(Context.SUBJECT, found.get().subject());
                return found.get();
            }
        }
        String challenges = all.stream().map(Authenticator::challenge).filter(Objects::nonNull).distinct()
            .collect(Collectors.joining(", "));
        if (!challenges.isEmpty()) {
            ctx.header("WWW-Authenticate", challenges);
        }
        String hints = all.stream().map(Authenticator::hint).distinct().collect(Collectors.joining(" or "));
        throw HttpStatusException.unauthorized("Sign in first: " + (hints.isEmpty() ? "send credentials" : hints) + ".");
    }
}
