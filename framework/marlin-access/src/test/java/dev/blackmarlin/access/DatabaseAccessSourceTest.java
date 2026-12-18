package dev.blackmarlin.access;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.access.app.OpsModule;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestUser;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Roles, permissions and stored groups from the database, granted with AccessAdmin. */
@MarlinTest(OpsModule.class)
class DatabaseAccessSourceTest {

    @Test
    void aRoleGrantedInTheDatabaseLetsTheCallerIn(TestClient client, AccessAdmin admin) {
        assertEquals(403, client.as(TestUser.of("ada")).get("/reports").status());
        admin.grantRole("ada", "ANALYST");
        assertEquals(200, client.as(TestUser.of("ada")).get("/reports").status());
        assertEquals(List.of("ANALYST"), admin.rolesOf("ada"));
        admin.revokeRole("ada", "ANALYST");
        assertEquals(403, client.as(TestUser.of("ada")).get("/reports").status());
    }

    @Test
    void grantsAndRevokesAreAudited(AccessAdmin admin) {
        java.util.List<dev.blackmarlin.core.audit.AuditEvent> events = new java.util.concurrent.CopyOnWriteArrayList<>();
        dev.blackmarlin.core.audit.Audit before = dev.blackmarlin.core.audit.Audit.current();
        new dev.blackmarlin.core.audit.Audit(List.of(events::add), false, java.time.Clock.systemUTC()).install();
        try {
            admin.grantRole("dot", "ANALYST");
            admin.revokeRole("dot", "ANALYST");
        } finally {
            before.install();
        }
        assertEquals(List.of("access.role-granted dot {role=ANALYST}", "access.role-revoked dot {role=ANALYST}"),
            events.stream().map(e -> e.action() + " " + e.target() + " " + e.details()).toList());
    }

    @Test
    void theTokensRolesStillCount(TestClient client) {
        assertEquals(200, client.as(TestUser.of("carl").roles("ANALYST")).get("/reports").status());
    }

    @Test
    void permissionsComeFromRolesAndTheRolesTheyInherit(TestClient client, AccessAdmin admin) {
        admin.grantRole("bob", "ADMIN");
        admin.inherit("ADMIN", "SUPPORT");
        assertEquals(403, client.as(TestUser.of("bob")).post("/refunds", null).status());
        admin.grantPermission("SUPPORT", "orders:refund");
        assertEquals(204, client.as(TestUser.of("bob")).post("/refunds", null).status());
        // A token role gets the database's permissions too.
        assertEquals(204, client.as(TestUser.of("dora").roles("SUPPORT")).post("/refunds", null).status());
    }

    @Test
    void storedGroupMembersAreManagedInTheDatabase(TestClient client, AccessAdmin admin) {
        admin.grantRole("grace", "SRE");
        assertEquals(403, client.as(TestUser.of("grace")).post("/pages", null).status());
        admin.addToRoleGroup("ON_CALL", "SRE");
        assertEquals(204, client.as(TestUser.of("grace")).post("/pages", null).status());
        assertEquals(List.of("SRE"), admin.membersOf("ON_CALL", "role"));
        admin.removeFromRoleGroup("ON_CALL", "SRE");
        assertEquals(403, client.as(TestUser.of("grace")).post("/pages", null).status());
    }

    @Test
    void aPermissionGroupGrantedToARoleGivesAllItsPermissions(TestClient client, AccessAdmin admin) {
        admin.grantRole("hal", "WRITER");
        admin.grantPermissionGroup("WRITER", "EDITOR");
        assertEquals(204, client.as(TestUser.of("hal")).post("/posts", null).status());
    }

    @Test
    void groupsDefinedInCodeCantBeEditedHere(AccessAdmin admin) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> admin.addToPermissionGroup("EDITOR", "posts:delete"));
        assertTrue(e.getMessage().contains("EDITOR's members are listed in code (@PermissionGroup.Members)"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> admin.addToRoleGroup("NIGHT_SHIFT", "SRE"));
        assertThrows(IllegalArgumentException.class, () -> admin.grantPermissionGroup("WRITER", "MISSING"));
    }

    @Test
    void theNamesTheCodeUsesAreInTheDatabase(Db db) {
        List<String> roles = db.query("select name from marlin_roles order by name", row -> row.getString(1));
        assertTrue(roles.contains("ANALYST"), roles.toString());
        List<String> permissions = db.query("select name from marlin_permissions order by name", row -> row.getString(1));
        assertTrue(permissions.containsAll(List.of("orders:refund", "posts:publish", "posts:write")), permissions.toString());
        List<String> groups = db.query("select name || ':' || kind || ':' || stored from marlin_groups order by name",
            row -> row.getString(1));
        assertEquals(List.of("EDITOR:permission:FALSE", "ON_CALL:role:TRUE"), groups);
    }
}
