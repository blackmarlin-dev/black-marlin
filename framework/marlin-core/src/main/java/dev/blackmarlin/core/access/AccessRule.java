package dev.blackmarlin.core.access;

import java.util.List;
import java.util.stream.Collectors;

/**
 * What a route requires of its caller, built by the generated wiring from {@code @Authenticated},
 * {@code @Roles} and {@code @Permission}:
 *
 * <pre>{@code
 * AccessRule.authenticated().anyRole("ADMIN", "SUPPORT").allPermissions("orders:read", "orders:export")
 * }</pre>
 *
 * <p>Every requirement must hold. Within one, {@code any} needs one of the names and {@code all}
 * needs every one. {@code @Public} routes have no rule.
 */
public record AccessRule(List<Requirement> requirements) {

    /** Roles or permissions the caller must hold. */
    public record Requirement(Kind kind, List<String> names, boolean all) {

        public Requirement {
            names = List.copyOf(names);
            if (names.isEmpty()) {
                throw new IllegalArgumentException("A " + kind.word + " requirement needs at least one name.");
            }
        }

        boolean satisfiedBy(Principal principal) {
            var held = kind == Kind.ROLE ? principal.roles() : principal.permissions();
            return all ? held.containsAll(names) : names.stream().anyMatch(held::contains);
        }

        /** For people: "role ADMIN", "roles ADMIN or SUPPORT", "permissions a and b". */
        public String describe() {
            String word = names.size() == 1 ? kind.word : kind.word + "s";
            return word + " " + names.stream().collect(Collectors.joining(all ? " and " : " or "));
        }
    }

    public enum Kind {
        ROLE("role"), PERMISSION("permission");

        private final String word;

        Kind(String word) {
            this.word = word;
        }
    }

    public AccessRule {
        requirements = List.copyOf(requirements);
    }

    /** Any signed-in caller. */
    public static AccessRule authenticated() {
        return new AccessRule(List.of());
    }

    public AccessRule anyRole(String... roles) {
        return and(new Requirement(Kind.ROLE, List.of(roles), false));
    }

    public AccessRule allRoles(String... roles) {
        return and(new Requirement(Kind.ROLE, List.of(roles), true));
    }

    public AccessRule anyPermission(String... permissions) {
        return and(new Requirement(Kind.PERMISSION, List.of(permissions), false));
    }

    public AccessRule allPermissions(String... permissions) {
        return and(new Requirement(Kind.PERMISSION, List.of(permissions), true));
    }

    private AccessRule and(Requirement requirement) {
        var all = new java.util.ArrayList<>(requirements);
        all.add(requirement);
        return new AccessRule(all);
    }

    /** For people: "signed in", or "roles ADMIN or SUPPORT, and permission orders:refund". */
    public String describe() {
        return requirements.isEmpty() ? "signed in"
            : requirements.stream().map(Requirement::describe).collect(Collectors.joining(", and "));
    }
}
