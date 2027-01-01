package dev.blackmarlin.access;

import dev.blackmarlin.core.audit.Audit;
import dev.blackmarlin.data.Db;
import java.util.List;
import java.util.Map;

/**
 * Grants and revokes access stored by {@link DatabaseAccessSource}: roles of users, permissions of
 * roles, role inheritance, and members of stored groups. Every change clears this instance's
 * cache. Granting what is already granted, or revoking what isn't, does nothing.
 *
 * <pre>{@code
 * admin.grantRole("user-42", "SUPPORT");
 * admin.grantPermission("SUPPORT", "orders:refund");
 * admin.inherit("ADMIN", "SUPPORT");                 // admins can do what support can
 * admin.addToRoleGroup("ON_CALL", "SRE");            // ON_CALL is @RoleGroup.Stored
 * }</pre>
 */
public final class AccessAdmin {

    private final Db db;
    private final AccessNames names;
    private final DatabaseAccessSource source;

    AccessAdmin(Db db, AccessNames names, DatabaseAccessSource source) {
        this.db = db;
        this.names = names;
        this.source = source;
    }

    public void grantRole(String subject, String role) {
        insert("marlin_user_roles", "subject", subject, "role", role);
        source.invalidate(subject);
        Audit.success("access.role-granted", subject, Map.of("role", role));
    }

    public void revokeRole(String subject, String role) {
        db.update("delete from marlin_user_roles where subject = ? and role = ?", subject, role);
        source.invalidate(subject);
        Audit.success("access.role-revoked", subject, Map.of("role", role));
    }

    /** The roles granted to {@code subject} in the database, sorted; without inherited roles or token roles. */
    public List<String> rolesOf(String subject) {
        return DatabaseAccessSource.sorted(db.query("select role from marlin_user_roles where subject = ?",
            row -> row.getString(1), subject));
    }

    public void grantPermission(String role, String permission) {
        insert("marlin_role_permissions", "role", role, "permission", permission);
        source.invalidateAll();
        Audit.success("access.permission-granted", role, Map.of("permission", permission));
    }

    public void revokePermission(String role, String permission) {
        db.update("delete from marlin_role_permissions where role = ? and permission = ?", role, permission);
        source.invalidateAll();
        Audit.success("access.permission-revoked", role, Map.of("permission", permission));
    }

    /** The permissions granted to {@code role} directly, sorted. */
    public List<String> permissionsOf(String role) {
        return DatabaseAccessSource.sorted(db.query("select permission from marlin_role_permissions where role = ?",
            row -> row.getString(1), role));
    }

    /** Holding {@code role} also grants {@code inherited}, and what that grants. */
    public void inherit(String role, String inherited) {
        if (role.equals(inherited)) {
            throw new IllegalArgumentException(role + " can't inherit itself. Remove " + role
                + " from its own inherited roles, or inherit a different role.");
        }
        insert("marlin_role_inherits", "role", role, "inherits", inherited);
        source.invalidateAll();
        Audit.success("access.role-inherited", role, Map.of("inherits", inherited));
    }

    public void stopInheriting(String role, String inherited) {
        db.update("delete from marlin_role_inherits where role = ? and inherits = ?", role, inherited);
        source.invalidateAll();
        Audit.success("access.role-uninherited", role, Map.of("inherits", inherited));
    }

    /** Holding {@code role} grants every permission of the permission group. */
    public void grantPermissionGroup(String role, String group) {
        if (names.group("permission", group).isEmpty()) {
            throw new IllegalArgumentException("No permission group is named " + group + ". Define it in code with"
                + " @PermissionGroup.Members or @PermissionGroup.Stored on a String constant.");
        }
        insert("marlin_role_permission_groups", "role", role, "group_name", group);
        source.invalidateAll();
        Audit.success("access.permission-group-granted", role, Map.of("group", group));
    }

    public void revokePermissionGroup(String role, String group) {
        db.update("delete from marlin_role_permission_groups where role = ? and group_name = ?", role, group);
        source.invalidateAll();
        Audit.success("access.permission-group-revoked", role, Map.of("group", group));
    }

    public void addToRoleGroup(String group, String role) {
        addMember(group, "role", role);
        Audit.success("access.group-member-added", group, Map.of("role", role));
    }

    public void removeFromRoleGroup(String group, String role) {
        removeMember(group, "role", role);
        Audit.success("access.group-member-removed", group, Map.of("role", role));
    }

    public void addToPermissionGroup(String group, String permission) {
        addMember(group, "permission", permission);
        Audit.success("access.group-member-added", group, Map.of("permission", permission));
    }

    public void removeFromPermissionGroup(String group, String permission) {
        removeMember(group, "permission", permission);
        Audit.success("access.group-member-removed", group, Map.of("permission", permission));
    }

    /** The members of a stored group, sorted. */
    public List<String> membersOf(String group, String kind) {
        storedGroup(group, kind);
        return DatabaseAccessSource.sorted(db.query("select member from marlin_group_members where group_name = ? and kind = ?",
            row -> row.getString(1), group, kind));
    }

    private void addMember(String group, String kind, String member) {
        storedGroup(group, kind);
        db.update("insert into marlin_group_members (group_name, kind, member) select cast(? as varchar(200)), cast(? as varchar(20)), cast(? as varchar(200)) where not exists"
            + " (select 1 from marlin_group_members where group_name = ? and kind = ? and member = ?)",
            group, kind, member, group, kind, member);
        source.invalidateAll();
    }

    private void removeMember(String group, String kind, String member) {
        storedGroup(group, kind);
        db.update("delete from marlin_group_members where group_name = ? and kind = ? and member = ?", group, kind, member);
        source.invalidateAll();
    }

    private void storedGroup(String group, String kind) {
        String annotation = kind.equals("role") ? "@RoleGroup" : "@PermissionGroup";
        AccessNames.Group found = names.group(kind, group).orElseThrow(() -> new IllegalArgumentException("No " + kind
            + " group is named " + group + ". Define it in code with " + annotation + ".Stored on a String constant."));
        if (!found.stored()) {
            throw new IllegalArgumentException(group + "'s members are listed in code (" + annotation + ".Members), so they"
                + " can't be changed here. Change them in code, or make the group " + annotation + ".Stored.");
        }
    }

    private void insert(String table, String firstColumn, String first, String secondColumn, String second) {
        db.update("insert into " + table + " (" + firstColumn + ", " + secondColumn + ") select cast(? as varchar(200)), cast(? as varchar(200)) where not exists"
            + " (select 1 from " + table + " where " + firstColumn + " = ? and " + secondColumn + " = ?)",
            first, second, first, second);
    }
}
