package dev.blackmarlin.security;

import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.Guard;
import java.util.Set;

/** Allows the request when the principal has any of the roles. Run it after {@link JwtGuard}. */
public final class RoleGuard implements Guard {

    private final Set<String> roles;

    private RoleGuard(Set<String> roles) {
        this.roles = roles;
    }

    public static RoleGuard anyOf(String... roles) {
        return new RoleGuard(Set.of(roles));
    }

    @Override
    public boolean canActivate(Context ctx) {
        return Principal.current(ctx).map(p -> p.roles().stream().anyMatch(roles::contains)).orElse(false);
    }
}
