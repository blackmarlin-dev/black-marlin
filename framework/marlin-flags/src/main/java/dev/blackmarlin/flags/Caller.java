package dev.blackmarlin.flags;

import dev.blackmarlin.core.access.Principal;
import java.util.Set;

/**
 * Who a flag is decided for.
 *
 * @param subject the account, or null for a caller who isn't signed in
 * @param roles   the caller's roles
 * @param tenant  the caller's tenant, or null
 */
public record Caller(String subject, Set<String> roles, String tenant) {

    public Caller {
        roles = roles == null ? Set.of() : Set.copyOf(roles);
    }

    /** No one signed in. */
    public static Caller anonymous() {
        return new Caller(null, Set.of(), null);
    }

    /** An account, such as in a job that acts for it. */
    public static Caller account(String subject) {
        return new Caller(subject, Set.of(), null);
    }

    /** A signed-in caller, and their tenant or null. */
    public static Caller of(Principal principal, String tenant) {
        return new Caller(principal.subject(), principal.roles(), tenant);
    }
}
