package dev.blackmarlin.core.access;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * What a route requires of its caller, built by the generated wiring from {@code @Authenticated},
 * {@code @Roles}, {@code @Permission}, {@code @RoleGroup} and {@code @PermissionGroup}:
 *
 * <pre>{@code
 * AccessRule.authenticated().anyRole("ADMIN", "SUPPORT").allPermissions("orders:read", "orders:export")
 * }</pre>
 *
 * <p>Every requirement must hold. Within one, {@code any} needs one of the names and {@code all}
 * needs every one. A caller is in a role group when they hold one of its roles, and has a
 * permission group when they hold all of its permissions. {@code @Public} routes have no rule.
 */
public record AccessRule(List<Requirement> requirements) {

    /**
     * Roles, permissions or groups the caller must hold.
     *
     * @param groups for the group kinds, the groups named in {@code names}, in the same order
     */
    public record Requirement(Kind kind, List<String> names, boolean all, List<AccessGroup> groups) {

        public Requirement {
            names = List.copyOf(names);
            groups = List.copyOf(groups);
            if (names.isEmpty()) {
                throw new IllegalArgumentException("A " + kind.word + " requirement needs at least one name.");
            }
            if (kind.isGroup() != !groups.isEmpty()) {
                throw new IllegalArgumentException("A " + kind.word + " requirement " + (kind.isGroup() ? "needs" : "takes no")
                    + " groups.");
            }
        }

        public Requirement(Kind kind, List<String> names, boolean all) {
            this(kind, names, all, List.of());
        }

        boolean satisfiedBy(Principal principal, AccessSource source) throws Exception {
            return switch (kind) {
                case ROLE -> matches(principal.roles());
                case PERMISSION -> matches(principal.permissions());
                case ROLE_GROUP, PERMISSION_GROUP -> {
                    int held = 0;
                    for (AccessGroup group : groups) {
                        if (holds(principal, group, source)) {
                            if (!all) {
                                yield true;
                            }
                            held++;
                        }
                    }
                    yield all && held == groups.size();
                }
            };
        }

        private boolean matches(Set<String> held) {
            return all ? held.containsAll(names) : names.stream().anyMatch(held::contains);
        }

        private boolean holds(Principal principal, AccessGroup group, AccessSource source) throws Exception {
            Kind memberKind = kind == Kind.ROLE_GROUP ? Kind.ROLE : Kind.PERMISSION;
            Collection<String> members = group.stored() ? source.members(group, memberKind) : group.members();
            if (members.isEmpty()) {
                return false;
            }
            return kind == Kind.ROLE_GROUP
                ? members.stream().anyMatch(principal.roles()::contains)
                : principal.permissions().containsAll(members);
        }

        /** For people: "role ADMIN", "roles ADMIN or SUPPORT", "role group ENGINEERING (BACKEND or FRONTEND)". */
        public String describe() {
            String word = names.size() == 1 ? kind.word : kind.word + "s";
            List<String> shown = kind.isGroup() ? groups.stream().map(this::describe).toList() : names;
            return word + " " + String.join(all ? " and " : " or ", shown);
        }

        private String describe(AccessGroup group) {
            if (group.stored()) {
                return group.name() + " (members in database)";
            }
            String joiner = kind == Kind.ROLE_GROUP ? " or " : " and ";
            return group.name() + " (" + String.join(joiner, group.members()) + ")";
        }
    }

    public enum Kind {
        ROLE("role"), PERMISSION("permission"), ROLE_GROUP("role group"), PERMISSION_GROUP("permission group");

        private final String word;

        Kind(String word) {
            this.word = word;
        }

        boolean isGroup() {
            return this == ROLE_GROUP || this == PERMISSION_GROUP;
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

    /** The caller holds a role from one of the groups. */
    public AccessRule anyRoleGroup(AccessGroup... groups) {
        return and(group(Kind.ROLE_GROUP, groups, false));
    }

    /** The caller holds a role from each of the groups. */
    public AccessRule allRoleGroups(AccessGroup... groups) {
        return and(group(Kind.ROLE_GROUP, groups, true));
    }

    /** The caller holds every permission of one of the groups. */
    public AccessRule anyPermissionGroup(AccessGroup... groups) {
        return and(group(Kind.PERMISSION_GROUP, groups, false));
    }

    /** The caller holds every permission of each of the groups. */
    public AccessRule allPermissionGroups(AccessGroup... groups) {
        return and(group(Kind.PERMISSION_GROUP, groups, true));
    }

    /** The stored groups this rule names; the app checks at startup that its AccessSource can read them. */
    public List<AccessGroup> storedGroups() {
        return requirements.stream().flatMap(r -> r.groups().stream()).filter(AccessGroup::stored).toList();
    }

    private static Requirement group(Kind kind, AccessGroup[] groups, boolean all) {
        return new Requirement(kind, List.of(groups).stream().map(AccessGroup::name).toList(), all, List.of(groups));
    }

    private AccessRule and(Requirement requirement) {
        var all = new ArrayList<>(requirements);
        all.add(requirement);
        return new AccessRule(all);
    }

    /** For people: "signed in", or "roles ADMIN or SUPPORT, and permission orders:refund". */
    public String describe() {
        return requirements.isEmpty() ? "signed in"
            : requirements.stream().map(Requirement::describe).collect(Collectors.joining(", and "));
    }
}
