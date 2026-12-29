package dev.blackmarlin.testing;

import dev.blackmarlin.core.access.Principal;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A signed-in caller for tests, without real tokens:
 *
 * <pre>{@code
 * client.as(TestUser.of("ada").roles("ADMIN")).delete("/orders/7")
 * }</pre>
 *
 * <p>Only apps started by {@link TestApp} accept it, and only from that app's own client.
 */
public final class TestUser {

    private final String subject;
    private final Set<String> roles;
    private final Set<String> permissions;
    private final Map<String, Object> claims;

    private TestUser(String subject, Set<String> roles, Set<String> permissions, Map<String, Object> claims) {
        this.subject = subject;
        this.roles = roles;
        this.permissions = permissions;
        this.claims = claims;
    }

    /** The caller's subject, such as the account id other callers send to reach it. */
    public String subject() {
        return subject;
    }

    /** A caller with this subject and no roles or permissions. */
    public static TestUser of(String subject) {
        if (subject == null || subject.isBlank()) {
            throw new IllegalArgumentException("A test user needs a subject, such as TestUser.of(\"ada\").");
        }
        return new TestUser(subject, Set.of(), Set.of(), Map.of());
    }

    /** This caller with these roles added. */
    public TestUser roles(String... roles) {
        Set<String> all = new LinkedHashSet<>(this.roles);
        all.addAll(List.of(roles));
        return new TestUser(subject, all, permissions, claims);
    }

    /** This caller with these permissions added. */
    public TestUser permissions(String... permissions) {
        Set<String> all = new LinkedHashSet<>(this.permissions);
        all.addAll(List.of(permissions));
        return new TestUser(subject, roles, all, claims);
    }

    /**
     * This caller with a claim added, as a token would carry it, such as the tenant:
     * {@code TestUser.of("ada").claim("tenant", "acme")}.
     *
     * @param name  the claim name
     * @param value a string, number, boolean or list of them
     * @return the caller with the claim
     */
    public TestUser claim(String name, Object value) {
        Map<String, Object> all = new java.util.LinkedHashMap<>(claims);
        all.put(name, value);
        return new TestUser(subject, roles, permissions, all);
    }

    /**
     * This caller signed in with a second factor just now, as {@code @SecondFactor} routes need:
     * the {@code amr} claim includes {@code mfa}, and {@code auth_time} is now.
     */
    public TestUser secondFactor() {
        return secondFactorAt(java.time.Instant.now());
    }

    /** This caller signed in with a second factor at {@code when}, such as long enough ago to need it again. */
    public TestUser secondFactorAt(java.time.Instant when) {
        return claim("amr", List.of("pwd", "mfa")).claim("auth_time", when.getEpochSecond());
    }

    Principal principal() {
        return new Principal(subject, roles, permissions, claims);
    }

    @Override
    public String toString() {
        return subject + " " + roles + " " + permissions + (claims.isEmpty() ? "" : " " + claims);
    }
}
