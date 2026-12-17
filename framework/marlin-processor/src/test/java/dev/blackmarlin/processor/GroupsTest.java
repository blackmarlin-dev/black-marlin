package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** {@code @RoleGroup} and {@code @PermissionGroup}, their definitions, and every build error they add. */
class GroupsTest {

    private static final String IMPORTS = """
        package shop;

        import static dev.blackmarlin.annotations.Match.ALL;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        """;

    private static final String GROUPS = IMPORTS + """
        public final class Groups {
            @RoleGroup.Members({"BACKEND", "FRONTEND"})
            public static final String ENGINEERING = "ENGINEERING";

            @RoleGroup.Stored
            public static final String ON_CALL = "ON_CALL";

            @PermissionGroup.Members({"posts:write", "posts:publish"})
            public static final String EDITOR = "EDITOR";
        }
        """;

    /** An app with the Groups class above (or {@code groups}) and a controller {@code Api} with the given body. */
    private static Compilation api(String body, String groups) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.AppModule", IMPORTS + "@Module(controllers = Api.class) public final class AppModule {}");
        sources.put("shop.Groups", groups);
        sources.put("shop.Api", IMPORTS + "@Controller(\"/api\")\npublic class Api {\n    public Api() {}\n" + body + "\n}");
        return Compilation.compile(sources);
    }

    private static Compilation api(String body) {
        return api(body, GROUPS);
    }

    @Test
    void routesNameGroupsAndTheWiringCarriesTheirMembers() {
        Compilation compilation = api("""
            @Get("/deploys") @RoleGroup(Groups.ENGINEERING) public String deploys() { return ""; }
            @Post("/pages") @RoleGroup(value = {"ENGINEERING", "ON_CALL"}, match = ALL) @PermissionGroup("EDITOR")
            public void page() {}
            """);
        compilation.assertSucceeded();
        String wiring = compilation.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains("// GET /api/deploys -> Api.deploys (role group ENGINEERING (BACKEND or FRONTEND))"), wiring);
        assertTrue(wiring.contains("AccessRule.authenticated().anyRoleGroup("
            + "dev.blackmarlin.core.access.AccessGroup.of(\"ENGINEERING\", \"BACKEND\", \"FRONTEND\"))"), wiring);
        assertTrue(wiring.contains(".allRoleGroups(dev.blackmarlin.core.access.AccessGroup.of(\"ENGINEERING\", \"BACKEND\","
            + " \"FRONTEND\"), dev.blackmarlin.core.access.AccessGroup.stored(\"ON_CALL\"))"
            + ".anyPermissionGroup(dev.blackmarlin.core.access.AccessGroup.of(\"EDITOR\", \"posts:write\", \"posts:publish\"))"),
            wiring);
        assertTrue(wiring.contains("(role groups ENGINEERING (BACKEND or FRONTEND) and ON_CALL (members in database),"
            + " and permission group EDITOR (posts:write and posts:publish))"), wiring);

        String metadata = compilation.resource("META-INF/marlin/marlin-metadata.json");
        assertTrue(metadata.contains("\"roleGroups\":[{\"name\":\"ENGINEERING\",\"kind\":\"role\",\"members\":[\"BACKEND\","
            + "\"FRONTEND\"],\"stored\":false}],\"roleGroupsMatch\":\"ANY\""), metadata);
        assertTrue(metadata.contains("\"groups\": [{\"name\":\"ENGINEERING\",\"kind\":\"role\",\"members\":[\"BACKEND\","
            + "\"FRONTEND\"],\"stored\":false},{\"name\":\"ON_CALL\",\"kind\":\"role\",\"members\":[],\"stored\":true},"
            + "{\"name\":\"EDITOR\",\"kind\":\"permission\",\"members\":[\"posts:write\",\"posts:publish\"],\"stored\":false}]"),
            metadata);
    }

    @Test
    void anUnknownGroupFailsTheBuild() {
        api("@Get @RoleGroup(\"ENGINERING\") public String list() { return \"\"; }")
            .assertError("@RoleGroup on Api.list names \"ENGINERING\", but no role group has that name. Did you mean"
                + " \"ENGINEERING\"?", "@RoleGroup.Members({...}) public static final String ENGINERING = \"ENGINERING\";");
    }

    @Test
    void aGroupOfTheOtherKindFailsTheBuild() {
        api("@Get @RoleGroup(\"EDITOR\") public String list() { return \"\"; }")
            .assertError("@RoleGroup on Api.list names \"EDITOR\", which is a permission group. Use @PermissionGroup(\"EDITOR\").");
        api("@Get @PermissionGroup(\"ENGINEERING\") public String list() { return \"\"; }")
            .assertError("which is a role group. Use @RoleGroup(\"ENGINEERING\").");
    }

    @Test
    void publicAndAGroupClash() {
        api("@Get @Public @RoleGroup(\"ENGINEERING\") public String list() { return \"\"; }")
            .assertError("Api.list is @Public and also requires a signed-in caller", "or remove it to require @RoleGroup");
    }

    @Test
    void groupsAreStringConstants() {
        String route = "@Get @Public public String list() { return \"\"; }";
        api(route, IMPORTS + """
            public final class Groups {
                @RoleGroup.Members("BACKEND") public static String ENGINEERING = "ENGINEERING";
            }
            """).assertError("@RoleGroup.Members goes on a static final String constant whose value is the group's name",
            "Groups.ENGINEERING isn't one.");
        api(route, IMPORTS + """
            public final class Groups {
                @RoleGroup.Members("BACKEND") @RoleGroup.Stored public static final String ENGINEERING = "ENGINEERING";
            }
            """).assertError("Groups.ENGINEERING has both @RoleGroup.Members and @RoleGroup.Stored");
        api(route, IMPORTS + """
            public final class Groups {
                @PermissionGroup.Members({}) public static final String EDITOR = "EDITOR";
            }
            """).assertError("The group EDITOR has no members, so nobody is in it");
        api(route, IMPORTS + """
            public final class Groups {
                @RoleGroup.Members("BACKEND") public static final String A = "TEAM";
                @RoleGroup.Members("FRONTEND") public static final String B = "TEAM";
            }
            """).assertError("Two role groups are named \"TEAM\". Rename one");
    }

    @Test
    void membersAreCheckedAgainstTheCatalog() {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.AppModule", IMPORTS + "@Module(controllers = Api.class) public final class AppModule {}");
        sources.put("shop.AppRoles", IMPORTS + """
            @RoleCatalog
            public final class AppRoles {
                public static final String BACKEND = "BACKEND";
                public static final String FRONTEND = "FRONTEND";
            }
            """);
        sources.put("shop.Groups", IMPORTS + """
            public final class Groups {
                @RoleGroup.Members({"BACKEND", "FRONTED"}) public static final String ENGINEERING = "ENGINEERING";
            }
            """);
        sources.put("shop.Api", IMPORTS + "@Controller(\"/api\") @Public public class Api { @Get public String list() { return \"\"; } }");
        Compilation.compile(sources).assertError(
            "The group ENGINEERING lists \"FRONTED\", which isn't in AppRoles. Did you mean \"FRONTEND\"?");
    }
}
