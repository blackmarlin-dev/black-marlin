package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/** @HttpClient interfaces: the code generated for them, their wiring, and the mistakes they catch. */
class HttpClientsTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.client.*;
        import dev.blackmarlin.core.async.Promise;
        import java.io.InputStream;
        import java.util.*;
        """;

    private static final String REPO = "public record Repo(String name, int stars) {}";

    private static Compilation compile(String... namesAndCode) {
        Map<String, String> sources = new LinkedHashMap<>();
        for (int i = 0; i < namesAndCode.length; i += 2) {
            sources.put("shop." + namesAndCode[i], IMPORTS + namesAndCode[i + 1]);
        }
        return Compilation.compile(sources);
    }

    /** A GitHub client with {@code body}, listed in a module. */
    private static Compilation github(String body) {
        return compile("Repo", REPO,
            "GitHub", "@HttpClient(\"github\")\npublic interface GitHub {\n" + body + "\n}",
            "AppModule", "@Module(providers = GitHub.class)\npublic final class AppModule {}");
    }

    @Nested
    class Generated {

        private final Compilation compilation = github("""
            @Get("/repos/{owner}/{repo}")
            Repo repo(@Param String owner, @Param("repo") String name);

            @Get("/users/{user}/repos")
            List<Repo> repos(@Param String user, @Query("per_page") int perPage, @Query String... topic);

            @Get("/repos/{owner}/{repo}")
            Optional<Repo> find(@Param String owner, @Param String repo);

            @Post("/repos/{owner}/{repo}/issues")
            void open(@Param String owner, @Param String repo, @Body Map<String, Object> issue, @Header("Idempotency-Key") String key);

            @Delete("/repos/{owner}/{repo}")
            Response remove(@Param String owner, @Param String repo);

            @Get("/readme")
            String readme();

            @Get("/archive")
            InputStream archive();

            @Get("/repos/{owner}/{repo}")
            Promise<Repo> later(@Param String owner, @Param String repo);

            @Put("/starred/{owner}/{repo}")
            Promise<Void> star(@Param String owner, @Param String repo);

            default String describe(String owner, String repo) {
                return repo(owner, repo).name();
            }
            """);

        @Test
        void eachMethodIsAFewLinesOnHttp() {
            compilation.assertSucceeded();
            String source = compilation.generatedSource("shop.GitHub_Client");
            assertTrue(source.contains("public final class GitHub_Client implements shop.GitHub"), source);
            assertTrue(source.contains(String.join("\n",
                "        return http.get(\"/repos/{owner}/{repo}\")",
                "            .path(\"owner\", owner)",
                "            .path(\"repo\", name)",
                "            .json(shop.Repo.class);")), source);
            assertTrue(source.contains(".query(\"per_page\", perPage)"), source);
            assertTrue(source.contains("java.lang.String... topic"), source);
            assertTrue(source.contains(".json(new tools.jackson.core.type.TypeReference<java.util.List<shop.Repo>>() {})"), source);
            assertTrue(source.contains(".optional(shop.Repo.class)"), source);
            assertTrue(source.contains(".body(issue)"), source);
            assertTrue(source.contains(".header(\"Idempotency-Key\", key)"), source);
            assertTrue(source.contains("dev.blackmarlin.core.async.Async.async(() -> http.get"), source);
            assertTrue(source.contains(".text();"), source);
            assertTrue(source.contains(".stream();"), source);
            assertFalse(source.contains("describe("), "default methods are left alone: " + source);
            assertTrue(source.contains("dev.blackmarlin.client.Http.fromConfig(config, \"github\")"), source);
        }

        @Test
        void theCallsAreInTheMetadata() {
            String metadata = compilation.resource("META-INF/marlin/marlin-metadata.json");
            assertTrue(metadata.contains("\"clients\": [{\"name\":\"github\",\"interface\":\"shop.GitHub\",\"calls\":["), metadata);
            assertTrue(metadata.contains("{\"name\":\"repo\",\"method\":\"GET\",\"path\":\"/repos/{owner}/{repo}\",\"params\":["
                + "{\"name\":\"owner\",\"in\":\"path\",\"type\":\"java.lang.String\"},{\"name\":\"repo\",\"in\":\"path\","
                + "\"type\":\"java.lang.String\"}],\"body\":null,\"returns\":\"shop.Repo\"}"), metadata);
            assertTrue(metadata.contains("{\"name\":\"Idempotency-Key\",\"in\":\"header\""), metadata);
            assertTrue(metadata.contains("\"body\":\"java.util.Map<java.lang.String,java.lang.Object>\""), metadata);
            assertTrue(metadata.contains("\"shop.Repo\":[{\"name\":\"name\""), "the records they read are in schemas: " + metadata);
        }

        @Test
        void theWiringBuildsItFromConfig() {
            String wiring = compilation.generatedSource("shop.AppModule_Wiring");
            assertTrue(wiring.contains("new shop.GitHub_Client(c.get(dev.blackmarlin.core.config.Config.class))"), wiring);
        }
    }

    @Test
    void aClassIsRejected() {
        compile("GitHub", "@HttpClient(\"github\")\npublic final class GitHub {}")
            .assertError("@HttpClient goes on an interface", "Make GitHub an interface");
    }

    @Test
    void theNameIsAConfigKey() {
        compile("GitHub", "@HttpClient(\"GitHub API\")\npublic interface GitHub {}")
            .assertError("needs a lower-case name such as @HttpClient(\"github\")", "marlin.clients.<name>");
    }

    @Test
    void aMethodNeedsAnHttpMethod() {
        github("Repo repo(@Param String owner);")
            .assertError("GitHub.repo has no @Get, @Post, @Put, @Patch or @Delete", "or make it a default method");
    }

    @Test
    void oneHttpMethodPerMethod() {
        github("@Get(\"/a\") @Post(\"/a\") Repo repo();").assertError("GitHub.repo has more than one of @Get");
    }

    @Test
    void everyParameterSaysWhereItGoes() {
        github("@Get(\"/repos/{owner}\") Repo repo(@Param String owner, String token);")
            .assertError("Parameter token of GitHub.repo has no @Param, @Query, @Header or @Body",
                "@Query(\"token\") sends it as ?token=..., @Header as a header, @Body as the JSON body.");
        github("@Get(\"/repos/{owner}\") Repo repo(String owner);")
            .assertError("Parameter owner of GitHub.repo has no @Param", "@Param fills {owner} in the path.");
    }

    @Test
    void aParameterGoesOnePlace() {
        github("@Get(\"/repos/{owner}\") Repo repo(@Param @Query String owner);")
            .assertError("Parameter owner of GitHub.repo has more than one of @Param");
    }

    @Test
    void everyPlaceholderIsFilled() {
        github("@Get(\"/repos/{owner}/{repo}\") Repo repo(@Param String owner);")
            .assertError("no parameter fills {repo}", "Add `@Param String repo`");
    }

    @Test
    void aParamNeedsItsPlaceholder() {
        github("@Get(\"/repos/{owner}\") Repo repo(@Param String owner, @Param String repo);")
            .assertError("@Param repo on GitHub.repo has no {repo} in the path", "or name one of {owner}");
    }

    @Test
    void aPlaceholderIsFilledOnce() {
        github("@Get(\"/repos/{owner}\") Repo repo(@Param String owner, @Param(\"owner\") String again);")
            .assertError("GitHub.repo fills {owner} twice");
    }

    @Test
    void oneBody() {
        github("@Post(\"/issues\") Repo open(@Body Repo a, @Body Repo b);")
            .assertError("GitHub.open has two @Body parameters", "put the fields in one record");
    }

    @Test
    void getHasNoBody() {
        github("@Get(\"/search\") List<Repo> search(@Body Repo query);")
            .assertError("GitHub.search is a @Get with a @Body", "send it as @Query parameters, or use @Post");
    }

    @Test
    void genericMethodsAreRejected() {
        github("@Get(\"/any\") <T> T any();").assertError("GitHub.any can't have type parameters");
    }

    @Test
    void rawOptionalIsRejected() {
        github("@SuppressWarnings(\"rawtypes\") @Get(\"/any\") Optional any();").assertError("GitHub.any returns a raw Optional");
    }

    @Test
    void itGoesInProviders() {
        compile("Repo", REPO,
            "GitHub", "@HttpClient(\"github\")\npublic interface GitHub { @Get(\"/x\") Repo x(); }",
            "AppModule", "@Module(controllers = GitHub.class)\npublic final class AppModule {}")
            .assertError("GitHub is an @HttpClient, so it goes in providers, not controllers");
    }

    @Test
    void anUnlistedClientIsAWarning() {
        Compilation c = compile("Repo", REPO,
            "GitHub", "@HttpClient(\"github\")\npublic interface GitHub { @Get(\"/x\") Repo x(); }",
            "AppModule", "@Module\npublic final class AppModule {}");
        c.assertSucceeded();
        c.assertWarning("GitHub is an @HttpClient but no @Module lists it in providers");
    }

    @Test
    void aClientAModuleBuildsItselfIsProvided() {
        Compilation c = compile("Repo", REPO,
            "GitHub", "@HttpClient(\"github\")\npublic interface GitHub { @Get(\"/x\") Repo x(); }",
            "AppModule", """
                @Module
                public final class AppModule {
                    @Provides
                    static GitHub github(dev.blackmarlin.core.config.Config config) {
                        return new GitHub_Client(dev.blackmarlin.client.Http.fromConfig(config, "github"));
                    }
                }
                """);
        c.assertSucceeded();
        assertTrue(c.warnings().stream().noneMatch(w -> w.contains("no @Module lists it")), c.warnings().toString());
    }

    @Test
    void aServiceInjectsTheInterface() {
        compile("Repo", REPO,
            "GitHub", "@HttpClient(\"github\")\npublic interface GitHub { @Get(\"/x\") Repo x(); }",
            "Stars", "public final class Stars { private final GitHub github; public Stars(GitHub github) { this.github = github; } }",
            "AppModule", "@Module(providers = {GitHub.class, Stars.class})\npublic final class AppModule {}")
            .assertSucceeded();
    }
}
