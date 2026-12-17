package dev.blackmarlin.security;

import dev.blackmarlin.core.http.Context;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** The authenticated caller, set on the request by {@link JwtGuard}. */
public record Principal(String subject, Set<String> roles, Map<String, Object> claims) {

    static final String ATTRIBUTE = "marlin.principal";

    public boolean hasRole(String role) {
        return roles.contains(role);
    }

    /** The principal of the current request, if authenticated. */
    public static Optional<Principal> current(Context ctx) {
        return Optional.ofNullable(ctx.attribute(ATTRIBUTE));
    }
}
