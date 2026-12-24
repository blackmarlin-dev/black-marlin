package dev.blackmarlin.flags;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.flags.app.FlagsTestModule;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestUser;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** @Flag routes, a flag decided once per request, and the controller `marlin add flags` writes. */
class FlagRoutesTest {

    /** An account in new-checkout's 50%, and one out of it. */
    private static String account(boolean in) {
        for (int i = 0; ; i++) {
            if (FlagRule.bucket("new-checkout", "u-" + i) < 50 == in) {
                return "u-" + i;
            }
        }
    }

    @Test
    void aFlaggedRouteIsThereOnlyForCallersTheFlagIsOnFor() {
        try (TestApp app = TestApp.builder(FlagsTestModule.class).start()) {
            assertEquals(404, app.client().get("/checkout/v2").status(), "not signed in");
            assertEquals(200, app.client().as(TestUser.of("u-x").roles("beta")).get("/checkout/v2").status());
            assertEquals(200, app.client().as(TestUser.of(account(true))).get("/checkout/v2").status());
            assertEquals(404, app.client().as(TestUser.of(account(false))).get("/checkout/v2").status());
            assertEquals(404, app.client().as(TestUser.of("u-x").roles("beta")).get("/checkout/off").status(), "a flag nobody set");
        }
    }

    @Test
    void aFlagIsDecidedOncePerRequest() {
        try (TestApp app = TestApp.builder(FlagsTestModule.class).start()) {
            Map<?, ?> first = app.client().get("/checkout/twice").json(Map.class);
            assertEquals(first.get("first"), first.get("second"), "the change waits for the next request");
            Map<?, ?> next = app.client().get("/checkout/twice").json(Map.class);
            assertEquals(!(Boolean) first.get("first"), next.get("first"), "the next request sees the change");
        }
    }

    @Test
    void clientsSeeTheirFlagsButNotTheRulesAndAdminsChangeThem() {
        try (TestApp app = TestApp.builder(FlagsTestModule.class).start()) {
            Map<?, ?> anonymous = app.client().get("/flags").json(Map.class);
            assertEquals(Map.of("dark-mode", true, "new-checkout", false, "pricing-v2", false), anonymous,
                "internal-tool has client: false");
            Map<?, ?> beta = app.client().as(TestUser.of("u-x").roles("beta")).get("/flags").json(Map.class);
            assertEquals(true, beta.get("new-checkout"));

            TestClient admin = app.client().as(TestUser.of("ops").roles("admin"));
            var set = admin.put("/flags/search-v2", Map.of("everyone", true, "description", "New search"));
            assertEquals(200, set.status(), set.body());
            assertEquals("ops", set.json(Map.class).get("updatedBy"));
            assertEquals(true, app.client().get("/flags").json(Map.class).get("search-v2"));
            List<?> rules = (List<?>) admin.get("/flags/rules").json();
            assertTrue(rules.stream().map(Map.class::cast).anyMatch(r -> r.get("name").equals("search-v2") && r.get("source").equals("DATABASE")));
            assertEquals(409, admin.put("/flags/dark-mode", Map.of("everyone", false)).status());
            assertEquals(403, app.client().as(TestUser.of("someone")).put("/flags/search-v2", Map.of("everyone", false)).status());
            assertEquals(204, admin.delete("/flags/search-v2").status());
            assertFalse(app.client().get("/flags").json(Map.class).containsKey("search-v2"));
        }
    }

    @Test
    void theDevUiListsFlagsAndTogglesDatabaseFlagsOnlyInDev() {
        try (TestApp app = TestApp.builder(FlagsTestModule.class).property("marlin.dev.enabled", "true").start()) {
            Map<?, ?> status = app.client().get("/_marlin/api/flags").json(Map.class);
            List<?> flags = (List<?>) status.get("flags");
            Map<?, ?> fixed = flags.stream().map(Map.class::cast).filter(f -> f.get("name").equals("new-checkout")).findFirst().orElseThrow();
            assertEquals("config", fixed.get("source"));
            assertEquals(List.of("beta"), fixed.get("roles"));
            assertEquals(List.of("never-set"), status.get("unknownRouteFlags"));

            assertEquals(403, app.client().post("/_marlin/api/flags/toggle?name=beta-banner", Map.of()).status(), "needs the Dev UI's header");
            TestClient dev = app.client().withHeader("X-Marlin-Dev", "1");
            Map<?, ?> on = dev.post("/_marlin/api/flags/toggle?name=beta-banner", Map.of()).json(Map.class);
            assertEquals(true, on.get("everyone"));
            assertEquals(true, app.client().get("/flags").json(Map.class).get("beta-banner"));
            assertEquals(false, dev.post("/_marlin/api/flags/toggle?name=beta-banner", Map.of()).json(Map.class).get("everyone"));
            assertEquals(409, dev.post("/_marlin/api/flags/toggle?name=dark-mode", Map.of()).status(), "fixed in configuration");
        }
        try (TestApp app = TestApp.builder(FlagsTestModule.class).start()) {
            assertEquals(404, app.client().get("/_marlin/api/flags").status());
        }
    }
}
