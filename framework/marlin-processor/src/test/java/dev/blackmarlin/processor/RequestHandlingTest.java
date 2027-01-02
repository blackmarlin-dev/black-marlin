package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/** @Header, validation, Promise returns and @ParamSource, including every build error they add. */
class RequestHandlingTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.core.async.Promise;
        import dev.blackmarlin.core.http.Context;
        import dev.blackmarlin.core.http.ParamResolver;
        import dev.blackmarlin.validation.*;
        import java.lang.annotation.*;
        import java.util.*;
        import java.util.concurrent.CompletableFuture;
        """;

    /** An app with one controller {@code Api} whose body is {@code controllerBody}, plus extra types. */
    private static Compilation app(String controllerBody, String... extra) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.AppModule", IMPORTS + "@Module(controllers = Api.class) public final class AppModule {}");
        sources.put("shop.Api", IMPORTS + "@dev.blackmarlin.annotations.Public @Controller(\"/api\")\npublic class Api {\n    public Api() {}\n" + controllerBody + "\n}");
        for (int i = 0; i < extra.length; i += 2) {
            sources.put("shop." + extra[i], IMPORTS + extra[i + 1]);
        }
        return Compilation.compile(sources);
    }

    // ------------------------------------------------------------------ what gets generated

    @Nested
    class ValidOrderApi {

        private final Compilation compilation = app("""
                @Post("/orders")
                public Order create(@Body Order order, @Header("X-Request-Id") String requestId) { return order; }

                @Get("/orders")
                public List<Order> list(@Query @Min(1) @Max(100) Integer limit, @Query @Pattern(regexp = "[a-z]+") String tag) {
                    return List.of();
                }

                @Get("/orders/{id}")
                public Promise<Order> one(@Param String id) { return Promise.resolve(null); }

                @Delete("/orders/{id}")
                public CompletableFuture<Void> remove(@Param String id) { return CompletableFuture.completedFuture(null); }
                """,
            "Order", """
                public record Order(@NotBlank @Size(max = 40) String customer, @Email(message = "isn't an email address") String email,
                                    @NotEmpty List<Line> lines, Optional<Address> shipTo, int priority) {}
                """,
            "Line", "public record Line(@NotBlank String sku, @Positive int quantity) {}",
            "Address", "public record Address(@NotBlank String city, @Pattern(regexp = \"[0-9]{5}\") String zip) {}");

        @Test
        void compiles() {
            compilation.assertSucceeded();
            assertTrue(compilation.warnings().isEmpty(), compilation.warnings().toString());
        }

        @Test
        void generatesAReadableValidatorPerRecord() {
            String order = compilation.generatedSource("shop.Order_Validator");
            assertTrue(order.contains("// customer: @NotBlank @Size(max = 40)"), order);
            assertTrue(order.contains("Check.notBlank(out, Violations.at(path, \"customer\"), value.customer(), \"\");"), order);
            assertTrue(order.contains("Check.size(out, Violations.at(path, \"customer\"), value.customer(), 0, 40, \"\");"), order);
            assertTrue(order.contains("shop.Line_Validator.validate(item, Violations.at(Violations.at(path, \"lines\"), i++), out);"), order);
            assertTrue(order.contains(".ifPresent(item -> shop.Address_Validator.validate("), order);
            assertFalse(order.contains("priority"), "fields without constraints get no code:\n" + order);
            String address = compilation.generatedSource("shop.Address_Validator");
            assertTrue(address.contains("private static final java.util.regex.Pattern ZIP_PATTERN = java.util.regex.Pattern.compile(\"[0-9]{5}\");"), address);
            assertTrue(compilation.hasClass("shop.Line_Validator"));
        }

        @Test
        void validatesTheBodyInline() {
            String wiring = compilation.generatedSource("shop.AppModule_Wiring");
            assertTrue(wiring.contains("api.create(shop.Order_Validator.checked(ctx.body(shop.Order.class)), ctx.header(\"X-Request-Id\", java.lang.String.class))"), wiring);
        }

        @Test
        void checksConstrainedParametersBeforeTheCall() {
            String wiring = compilation.generatedSource("shop.AppModule_Wiring");
            assertTrue(wiring.contains("var violations = new dev.blackmarlin.core.validation.Violations();"), wiring);
            assertTrue(wiring.contains("dev.blackmarlin.core.validation.Check.min(violations, \"limit\", limit, 1L, \"\");"), wiring);
            assertTrue(wiring.contains("dev.blackmarlin.core.validation.Check.pattern(violations, \"tag\", tag, TAG_PATTERN, \"\");"), wiring);
            assertTrue(wiring.contains("violations.throwIfAny();\n            var result = api.list(limit, tag);"), wiring);
        }

        @Test
        void awaitsPromisesAndFutures() {
            String wiring = compilation.generatedSource("shop.AppModule_Wiring");
            assertTrue(wiring.contains("var result = dev.blackmarlin.core.async.Async.await(api.one(ctx.pathParam(\"id\", java.lang.String.class)));"), wiring);
            assertTrue(wiring.contains("            dev.blackmarlin.core.async.Async.await(api.remove("), wiring);
            String metadata = compilation.resource("META-INF/marlin/marlin-metadata.json");
            assertTrue(metadata.contains("\"path\":\"/api/orders/{id}\",\"handler\":\"shop.Api#one\""), metadata);
            assertTrue(metadata.contains("\"returns\":\"shop.Order\""), metadata);
            assertTrue(metadata.contains("\"handler\":\"shop.Api#remove\""), metadata);
            assertTrue(metadata.contains("\"returns\":null,\"status\":204"), metadata);
        }

        @Test
        void describesConstraintsInMetadata() {
            String metadata = compilation.resource("META-INF/marlin/marlin-metadata.json");
            assertTrue(metadata.contains("{\"name\":\"customer\",\"type\":\"java.lang.String\",\"required\":true,\"constraints\":{\"minLength\":1,\"maxLength\":40},"
                + "\"checks\":[{\"check\":\"NotBlank\"},{\"check\":\"Size\",\"max\":40}]}"), metadata);
            assertTrue(metadata.contains("\"constraints\":{\"format\":\"email\"},\"checks\":[{\"check\":\"Email\",\"message\":\"isn't an email address\"}]"), metadata);
            assertTrue(metadata.contains("\"checks\":[{\"check\":\"Pattern\",\"regexp\":\"[0-9]{5}\"}]"), metadata);
            assertTrue(metadata.contains("\"checks\":[{\"check\":\"Positive\"}]"), metadata);
            assertTrue(metadata.contains("{\"name\":\"limit\",\"in\":\"query\",\"type\":\"java.lang.Integer\",\"required\":false,\"constraints\":{\"minimum\":1,\"maximum\":100}}"), metadata);
            assertTrue(metadata.contains("{\"name\":\"X-Request-Id\",\"in\":\"header\",\"type\":\"java.lang.String\",\"required\":false}"), metadata);
        }
    }

    @Test
    void customParameterAnnotation() {
        Compilation compilation = app(
            "@Get(\"/me\") public String me(@CurrentTenant Tenant tenant) { return tenant.name(); }",
            "Tenant", "public record Tenant(String name) {}",
            "TenantResolver", "public final class TenantResolver implements ParamResolver<Tenant> {"
                + " public TenantResolver() {} public Tenant resolve(Context ctx) { return new Tenant(\"acme\"); } }",
            "CurrentTenant", """
                @ParamSource(TenantResolver.class)
                @Retention(RetentionPolicy.CLASS)
                @Target(ElementType.PARAMETER)
                public @interface CurrentTenant {}
                """);
        compilation.assertSucceeded();
        String wiring = compilation.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains("private static final shop.TenantResolver TENANT_RESOLVER = new shop.TenantResolver();"), wiring);
        assertTrue(wiring.contains("api.me(TENANT_RESOLVER.resolve(ctx))"), wiring);
    }

    // ------------------------------------------------------------------ build errors: constraints

    private static Compilation body(String recordComponents) {
        return app("@Post public void create(@Body Form form) {}", "Form", "public record Form(" + recordComponents + ") {}");
    }

    @Test
    void notNullOnAPrimitive() {
        body("@NotNull int age").assertError("@NotNull on Form.age never fails: a missing int becomes 0", "Use Integer");
    }

    @Test
    void notBlankOnANumber() {
        body("@NotBlank int age").assertError("@NotBlank goes on a String, but Form.age is int", "Use @NotNull or @NotEmpty");
    }

    @Test
    void emailOnANumber() {
        body("@Email long id").assertError("@Email goes on a String, but Form.id is long", "Change the type or remove @Email");
    }

    @Test
    void sizeOnANumber() {
        body("@Size(max = 3) int count").assertError("@Size goes on a String, collection, map or array, but Form.count is int",
            "For numbers use @Min and @Max");
    }

    @Test
    void minOnAString() {
        body("@Min(1) String name").assertError("@Min goes on a number, but Form.name is String", "For text length use @Size");
    }

    @Test
    void sizeThatCanNeverPass() {
        body("@Size(min = 5, max = 2) String code").assertError("@Size(min = 5, max = 2) on Form.code can never pass",
            "Make max at least min");
    }

    @Test
    void negativeSize() {
        body("@Size(min = -1) String code").assertError("@Size(min = -1) on Form.code is negative", "Use 0 or more");
    }

    @Test
    void invalidPattern() {
        body("@Pattern(regexp = \"[a-z\") String code").assertError("@Pattern on Form.code isn't a valid regular expression",
            "Fix the expression");
    }

    @Test
    void minAboveMax() {
        body("@Min(10) @Max(5) int count").assertError("@Min(10) and @Max(5) on Form.count can never both pass",
            "Make @Max at least @Min");
    }

    @Test
    void constraintOnAQueryParameter() {
        app("@Get public String list(@Query @Email int page) { return \"\"; }")
            .assertError("@Email goes on a String, but query parameter 'page' is int");
    }

    @Test
    void constraintOnTheBodyParameter() {
        app("@Post public void create(@Body @NotNull Form form) {}", "Form", "public record Form(String name) {}")
            .assertError("Put constraints on the fields of Form, not on the @Body parameter");
    }

    @Test
    void constraintThatIsNeverChecked() {
        app("@Get public String hi(@NotNull Context ctx) { return \"\"; }")
            .assertError("Constraints on ctx are never checked", "Remove them");
    }

    @Test
    void aGenericBodyIsReadThroughATypeReference() {
        Compilation c = app("@Post public void create(@Body List<Line> lines) {}\n"
            + "@Post(\"/tags\") public void tag(@Body Map<String, List<String>> tags) {}",
            "Line", "public record Line(String sku, int quantity) {}");
        c.assertSucceeded();
        String wiring = c.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains(".body(new tools.jackson.core.type.TypeReference<java.util.List<shop.Line>>() {})"), wiring);
        assertTrue(wiring.contains("TypeReference<java.util.Map<java.lang.String,java.util.List<java.lang.String>>>() {})"), wiring);
        String metadata = c.resource("META-INF/marlin/marlin-metadata.json");
        assertTrue(metadata.contains("\"body\":\"java.util.List<shop.Line>\""), metadata);
    }

    @Test
    void aValidatedListBodyIsOneError() {
        Compilation c = app("@Post public void create(@Body List<Line> lines) {}", "Line", "public record Line(@NotBlank String sku) {}");
        c.assertError("@Body List<Line> holds Line, which has constraints", "`record Lines(List<Line> items)`");
        assertEquals(1, c.errors().size(), c.errors().toString());
    }

    @Test
    void aValidatedRecordDeepInAGenericBodyIsAnError() {
        app("@Post public void create(@Body Map<String, List<Line>> lines) {}", "Line", "public record Line(@NotBlank String sku) {}")
            .assertError("holds Line, which has constraints");
    }

    @Test
    void validatedArrayBody() {
        app("@Post public void create(@Body Line[] lines) {}", "Line", "public record Line(@NotBlank String sku) {}")
            .assertError("Validating a @Body array isn't supported yet", "record Lines(List<Line> items)");
    }

    // ------------------------------------------------------------------ build errors: parameter sources

    private static final String ANNOTATION = """
        @ParamSource(%s.class)
        @Retention(RetentionPolicy.CLASS)
        @Target(ElementType.PARAMETER)
        public @interface CurrentTenant {}
        """;

    @Test
    void resolverThatIsNotAParamResolver() {
        app("@Get public String me(@CurrentTenant String tenant) { return tenant; }",
            "CurrentTenant", ANNOTATION.formatted("Plain"),
            "Plain", "public final class Plain { public Plain() {} }")
            .assertError("Plain (the @ParamSource of @CurrentTenant) doesn't implement ParamResolver", "implements ParamResolver<T>");
    }

    @Test
    void resolverOfTheWrongType() {
        app("@Get public String me(@CurrentTenant String tenant) { return tenant; }",
            "CurrentTenant", ANNOTATION.formatted("Ids"),
            "Ids", "public final class Ids implements ParamResolver<Integer> { public Ids() {} public Integer resolve(Context c) { return 1; } }")
            .assertError("@CurrentTenant provides java.lang.Integer, but tenant is java.lang.String",
                "Change the parameter type to java.lang.Integer");
    }

    @Test
    void resolverThatCannotBeCreated() {
        app("@Get public String me(@CurrentTenant String tenant) { return tenant; }",
            "CurrentTenant", ANNOTATION.formatted("Lookup"),
            "Lookup", "public final class Lookup implements ParamResolver<String> {"
                + " public Lookup(String table) {} public String resolve(Context c) { return \"\"; } }")
            .assertError("Lookup needs a public no-argument constructor, or add it to providers");
    }
}
