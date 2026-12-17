package dev.blackmarlin.core.access;

import java.util.List;

/**
 * A named set of roles or permissions, as a route requirement. The generated wiring builds one
 * for each {@code @RoleGroup} or {@code @PermissionGroup} name from the group's definition:
 * members listed in code, or stored, so the {@link AccessSource} supplies them.
 *
 * @param name    the group's name, such as {@code "ENGINEERING"}
 * @param members the roles or permissions in the order they were declared, when defined in code;
 *                empty when stored
 * @param stored  true when the members live in the database
 */
public record AccessGroup(String name, List<String> members, boolean stored) {

    public AccessGroup {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("A group needs a name, such as ENGINEERING.");
        }
        members = List.copyOf(members.stream().distinct().toList());
        if (stored && !members.isEmpty()) {
            throw new IllegalArgumentException("Group " + name + " is stored, so its members come from the AccessSource,"
                + " not from code.");
        }
        if (!stored && members.isEmpty()) {
            throw new IllegalArgumentException("Group " + name + " has no members. List at least one, or make it stored.");
        }
    }

    /** A group whose members are listed in code. */
    public static AccessGroup of(String name, String... members) {
        return new AccessGroup(name, List.of(members), false);
    }

    /** A group whose members the {@link AccessSource} reads, such as from the database. */
    public static AccessGroup stored(String name) {
        return new AccessGroup(name, List.of(), true);
    }
}
