package dev.blackmarlin.access;

import java.util.List;

/**
 * Told after {@link AccessAdmin#grantRole} or {@link AccessAdmin#revokeRole} changes a subject's
 * roles, with the roles granted to them now (sorted, without inherited ones), such as to copy them
 * to another system. Added with {@link DatabaseAccessSource.Builder#onRolesChanged}.
 *
 * <p>It runs after the change, on the caller's thread. An exception is logged, and doesn't undo
 * the change or reach the caller.
 */
@FunctionalInterface
public interface RolesChanged {

    void changed(String subject, List<String> roles);
}
