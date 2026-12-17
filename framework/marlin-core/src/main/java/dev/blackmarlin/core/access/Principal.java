package dev.blackmarlin.core.access;

import dev.blackmarlin.core.http.Context;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The signed-in caller, as an {@link Authenticator} found it: who they are, the roles and
 * permissions they hold, and the claims their credential carried.
 *
 * @param subject     a stable id for the caller, such as a user id
 * @param roles       roles the caller holds, checked by {@code @Roles}
 * @param permissions permissions the caller holds, checked by {@code @Permission}
 * @param claims      everything else the credential said, such as JWT claims; may be empty
 */
public record Principal(String subject, Set<String> roles, Set<String> permissions, Map<String, Object> claims) {

    /** The request attribute that holds the principal once a route's access check has run. */
    public static final String ATTRIBUTE = "marlin.principal";

    public Principal {
        if (subject == null || subject.isBlank()) {
            throw new IllegalArgumentException("A principal needs a subject, such as the user's id.");
        }
        roles = Set.copyOf(roles);
        permissions = Set.copyOf(permissions);
        claims = Map.copyOf(claims);
    }

    /** A principal with roles only, for authenticators that don't use permissions. */
    public static Principal of(String subject, String... roles) {
        return new Principal(subject, Set.of(roles), Set.of(), Map.of());
    }

    public boolean hasRole(String role) {
        return roles.contains(role);
    }

    public boolean hasPermission(String permission) {
        return permissions.contains(permission);
    }

    /** The principal of the current request, once a non-public route's access check has run. */
    public static Optional<Principal> current(Context ctx) {
        return Optional.ofNullable(ctx.attribute(ATTRIBUTE));
    }
}
