package dev.blackmarlin.core.access;

import java.util.Set;

/**
 * Decides which roles and permissions a signed-in caller holds. Routes say what they require in
 * code; an access source says who holds it. Without one, the roles and permissions come from the
 * {@link Authenticator}, which usually means the token's claims.
 *
 * <p>Provide at most one, as a provider in any module. {@code marlin add access} provides
 * {@code DatabaseAccessSource} from {@code marlin-access}, which reads roles, permissions and
 * stored groups from the database. Write your own to ask another system:
 *
 * <pre>{@code
 * public final class DirectoryAccessSource implements AccessSource {
 *     public Principal resolve(Principal caller) {
 *         Set<String> roles = directory.groupsOf(caller.subject());
 *         return new Principal(caller.subject(), roles, caller.permissions(), caller.claims());
 *     }
 * }
 * }</pre>
 *
 * <p>Resolution runs once per request, before the route's access check, so cache what is slow
 * to look up.
 */
public interface AccessSource {

    /**
     * The caller with the roles and permissions this source grants. {@code authenticated} is the
     * principal the authenticator returned; keep its subject.
     */
    Principal resolve(Principal authenticated) throws Exception;

    /** True when this source can answer {@link #members} for stored groups. */
    default boolean storesGroups() {
        return false;
    }

    /**
     * The members of a stored group: roles for a role group, permissions for a permission group.
     * Called only when {@link #storesGroups()} is true.
     */
    default Set<String> members(AccessGroup group, AccessRule.Kind kind) throws Exception {
        throw new UnsupportedOperationException(getClass().getSimpleName() + " doesn't store groups, so " + group.name()
            + " has no members. Define the group's members in code, or provide an AccessSource that stores groups"
            + " (`marlin add access`).");
    }

    /** The default: the authenticator's roles and permissions, unchanged. */
    AccessSource TOKEN = authenticated -> authenticated;
}
