package dev.blackmarlin.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.security.groups.NoSourceModule;
import dev.blackmarlin.security.groups.TeamModule;
import dev.blackmarlin.security.groups.TwoSourcesModule;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestResponse;
import dev.blackmarlin.testing.TestUser;
import org.junit.jupiter.api.Test;

/** Role and permission groups at runtime, and an AccessSource deciding who holds what. */
@MarlinTest(TeamModule.class)
class GroupsTest {

    @Test
    void aRoleGroupNeedsOneOfItsRoles(TestClient client) {
        assertEquals(200, client.as(TestUser.of("bob").roles("FRONTEND")).get("/team/deploys").status());
        TestResponse denied = client.as(TestUser.of("bob").roles("SALES")).get("/team/deploys");
        assertEquals(403, denied.status());
        assertTrue(denied.body().contains("This route needs role group ENGINEERING (BACKEND or FRONTEND)."), denied.body());
    }

    @Test
    void theAccessSourceAddsRolesTheTokenDoesntHave(TestClient client) {
        TestResponse response = client.as(TestUser.of("ada")).get("/team/deploys");
        assertEquals(200, response.status(), response.body());
        assertEquals("[\"BACKEND\"]", response.body());
    }

    @Test
    void storedGroupMembersComeFromTheAccessSource(TestClient client) {
        assertEquals(204, client.as(TestUser.of("grace")).post("/team/pages", null).status());
        TestResponse denied = client.as(TestUser.of("ada")).post("/team/pages", null);
        assertEquals(403, denied.status());
        assertTrue(denied.body().contains("role group ON_CALL (members in database)"), denied.body());
    }

    @Test
    void aPermissionGroupNeedsAllOfItsPermissions(TestClient client) {
        assertEquals(204, client.as(TestUser.of("bob").permissions("posts:write", "posts:publish")).post("/team/posts", null)
            .status());
        assertEquals(403, client.as(TestUser.of("bob").permissions("posts:write")).post("/team/posts", null).status());
    }

    @Test
    void storedGroupsNeedASourceThatStoresThem() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> TestApp.start(NoSourceModule.class).close());
        assertTrue(e.getMessage().contains("TeamController#page requires group ON_CALL, whose members are stored, but no"
            + " AccessSource is provided. Add one with `marlin add access`"), e.getMessage());
    }

    @Test
    void onlyOneAccessSourceIsAllowed() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> TestApp.start(TwoSourcesModule.class).close());
        assertTrue(e.getMessage().contains("Only one AccessSource may decide who holds which roles"), e.getMessage());
    }
}
