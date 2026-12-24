package dev.blackmarlin.flags;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Set;
import java.util.TreeSet;

/**
 * Who a flag is on for. A flag is off for everyone while {@code enabled} is false; otherwise it's
 * on for every caller when {@code everyone} is true, and else for the callers it names: their
 * account, one of their roles, their tenant, or the {@code percentage} of accounts a stable hash
 * of the flag and the account picks. The same account is always in or out of a percentage, so it
 * doesn't flip between requests, and raising the percentage keeps those already in.
 *
 * @param name        the flag's name, such as {@code new-checkout}
 * @param description what it's for, or empty
 * @param enabled     false turns it off for everyone
 * @param everyone    on for every caller
 * @param accounts    on for these accounts (subjects)
 * @param roles       on for callers with one of these roles
 * @param tenants     on for these tenants
 * @param percentage  on for this percentage of signed-in accounts, 0 to 100
 * @param client      whether the TypeScript client's {@code flags()} lists it
 * @param source      where it's set: configuration, fixed for the deployment, or the database
 * @param updatedAt   when the database row last changed, or null for configuration
 * @param updatedBy   who changed it last, or empty
 */
public record FlagRule(String name, String description, boolean enabled, boolean everyone, Set<String> accounts, Set<String> roles,
                       Set<String> tenants, int percentage, boolean client, Source source, Instant updatedAt, String updatedBy) {

    /** Where a flag is set. */
    public enum Source {
        /** {@code marlin.flags.<name>}: fixed for the deployment. */
        CONFIG,
        /** The {@code marlin_flags} table: changed at runtime. */
        DATABASE
    }

    public FlagRule {
        accounts = Set.copyOf(new TreeSet<>(accounts));
        roles = Set.copyOf(new TreeSet<>(roles));
        tenants = Set.copyOf(new TreeSet<>(tenants));
        description = description == null ? "" : description;
        updatedBy = updatedBy == null ? "" : updatedBy;
    }

    /**
     * Changes to a database flag, as a request body; null leaves a value as it is, or for a new
     * flag, takes its default (enabled, off for everyone, listed for clients).
     */
    public record Change(String description, Boolean enabled, Boolean everyone, Set<String> accounts, Set<String> roles,
                         Set<String> tenants, Integer percentage, Boolean client) {
    }

    /** Whether the flag is on for {@code caller}. */
    public boolean on(Caller caller) {
        if (!enabled) {
            return false;
        }
        if (everyone) {
            return true;
        }
        if (caller.subject() != null && accounts.contains(caller.subject())) {
            return true;
        }
        for (String role : caller.roles()) {
            if (roles.contains(role)) {
                return true;
            }
        }
        if (caller.tenant() != null && tenants.contains(caller.tenant())) {
            return true;
        }
        return percentage > 0 && caller.subject() != null && bucket(name, caller.subject()) < percentage;
    }

    /** From 0 to 99: where an account falls in a flag's rollout, the same every time. */
    static int bucket(String flag, String subject) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest((flag + ":" + subject).getBytes(StandardCharsets.UTF_8));
            int value = ((hash[0] & 0xff) << 24) | ((hash[1] & 0xff) << 16) | ((hash[2] & 0xff) << 8) | (hash[3] & 0xff);
            return Integer.remainderUnsigned(value, 100);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
