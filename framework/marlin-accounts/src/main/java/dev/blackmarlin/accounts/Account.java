package dev.blackmarlin.accounts;

import java.time.Instant;
import java.util.Set;

/**
 * A user account. {@code id} is the subject of the account's tokens, so marlin-access grants
 * and {@code @CurrentUser} refer to it.
 *
 * @param roles         put into access tokens; marlin-access can grant more
 * @param failedSignIns wrong passwords since the last successful sign-in
 * @param lockedUntil   sign-in is refused until then, after too many wrong passwords; or null
 */
public record Account(String id, String email, String passwordHash, Set<String> roles, Instant createdAt,
                      int failedSignIns, Instant lockedUntil, boolean disabled) {

    public Account {
        roles = Set.copyOf(roles);
    }

    Account withPasswordHash(String hash) {
        return new Account(id, email, hash, roles, createdAt, failedSignIns, lockedUntil, disabled);
    }

    Account withFailures(int failures, Instant lockedUntil) {
        return new Account(id, email, passwordHash, roles, createdAt, failures, lockedUntil, disabled);
    }

    Account withRoles(Set<String> roles) {
        return new Account(id, email, passwordHash, roles, createdAt, failedSignIns, lockedUntil, disabled);
    }

    Account withDisabled(boolean disabled) {
        return new Account(id, email, passwordHash, roles, createdAt, failedSignIns, lockedUntil, disabled);
    }

    @Override
    public String toString() {
        return "Account[id=" + id + ", email=" + email + ", roles=" + roles + ", disabled=" + disabled + "]";
    }
}
