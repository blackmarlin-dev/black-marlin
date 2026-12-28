package dev.blackmarlin.openapi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import dev.blackmarlin.core.Marlin;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.openapi.app.ProfileModule;
import dev.blackmarlin.openapi.app.ReportsModule;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SpecBuilderTest {

    @SuppressWarnings("unchecked")
    private static Map<String, Object> responses(Map<String, Object> spec, String path) {
        Map<String, Object> paths = (Map<String, Object>) spec.get("paths");
        Map<String, Object> get = (Map<String, Object>) ((Map<String, Object>) paths.get(path)).get("get");
        return (Map<String, Object>) get.get("responses");
    }

    @Test
    @SuppressWarnings("unchecked")
    void aDownloadIsABinaryBodyWithPartialAndNotModifiedResponsesAndAStreamIsEvents() {
        Map<String, Object> spec = (Map<String, Object>) Json.parse(SpecBuilder.build(Marlin.create(ReportsModule.class)));

        Map<String, Object> file = responses(spec, "/reports/latest.pdf");
        Map<String, Object> ok = (Map<String, Object>) file.get("200");
        assertEquals(Map.of("application/octet-stream", Map.of("schema", Map.of("type", "string", "format", "binary"))), ok.get("content"));
        assertEquals("Part of the file, for a Range request", ((Map<String, Object>) file.get("206")).get("description"));
        assertEquals(true, file.containsKey("304"));

        Map<String, Object> json = responses(spec, "/reports/latest");
        Map<String, Object> content = (Map<String, Object>) ((Map<String, Object>) json.get("200")).get("content");
        assertEquals(true, content.containsKey("application/json"));
        assertFalse(json.containsKey("206"));
        Map<String, Object> latest = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) spec.get("paths"))
            .get("/reports/latest")).get("get");
        assertEquals(List.of("reports"), latest.get("x-marlin-reads"));
        assertFalse(latest.containsKey("x-marlin-changes"));

        Map<String, Object> page = (Map<String, Object>) responses(spec, "/reports/dashboard").get("200");
        assertEquals(Map.of("text/html", Map.of("schema", Map.of("type", "string"))), page.get("content"));

        Map<String, Object> progress = responses(spec, "/reports/progress");
        Map<String, Object> events = (Map<String, Object>) progress.get("200");
        assertEquals(Map.of("text/event-stream", Map.of("schema", Map.of("type", "string"))), events.get("content"));
        assertEquals(true, progress.containsKey("503"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void aResponseRouteDocumentsEachStatusItLists() {
        Map<String, Object> spec = (Map<String, Object>) Json.parse(SpecBuilder.build(Marlin.create(ReportsModule.class)));
        Map<String, Object> archive = responses(spec, "/reports/archive");
        assertEquals(List.of("200", "202", "303"), archive.keySet().stream().filter(code -> code.compareTo("400") < 0).toList());
        Map<String, Object> json = Map.of("application/json", Map.of("schema", Map.of("$ref", "#/components/schemas/Summary")));
        assertEquals(json, ((Map<String, Object>) archive.get("202")).get("content"));
        assertEquals("Accepted; the work finishes later", ((Map<String, Object>) archive.get("202")).get("description"));
        assertEquals(Map.of("description", "Redirect to Location"), archive.get("303"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void anEnumFieldListsItsConstants() {
        Map<String, Object> spec = (Map<String, Object>) Json.parse(SpecBuilder.build(Marlin.create(ReportsModule.class)));
        Map<String, Object> schemas = (Map<String, Object>) ((Map<String, Object>) spec.get("components")).get("schemas");
        assertEquals(Map.of("type", "string", "enum", java.util.List.of("DAILY", "MONTHLY")), schemas.get("Period"));
        Map<String, Object> summary = (Map<String, Object>) ((Map<String, Object>) schemas.get("Summary")).get("properties");
        assertEquals(Map.of("$ref", "#/components/schemas/Period"), summary.get("period"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void aSealedInterfaceIsOneOfTheRecordsItPermits() {
        Map<String, Object> spec = (Map<String, Object>) Json.parse(SpecBuilder.build(Marlin.create(ReportsModule.class)));
        Map<String, Object> schemas = (Map<String, Object>) ((Map<String, Object>) spec.get("components")).get("schemas");
        assertEquals(Map.of("oneOf", java.util.List.of(Map.of("$ref", "#/components/schemas/Summary"),
            Map.of("$ref", "#/components/schemas/Queued"))), schemas.get("Rendering"));
        assertEquals(true, schemas.containsKey("Queued"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void aFormWithFilesIsMultipartAndItsUploadsAreBinary() {
        Map<String, Object> spec = (Map<String, Object>) Json.parse(SpecBuilder.build(Marlin.create(ReportsModule.class)));
        Map<String, Object> post = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) spec.get("paths"))
            .get("/reports")).get("post");
        Map<String, Object> content = (Map<String, Object>) ((Map<String, Object>) post.get("requestBody")).get("content");
        assertEquals(Map.of("schema", Map.of("$ref", "#/components/schemas/NewReport")), content.get("multipart/form-data"));

        Map<String, Object> schema = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) spec.get("components"))
            .get("schemas")).get("NewReport");
        Map<String, Object> file = (Map<String, Object>) ((Map<String, Object>) schema.get("properties")).get("file");
        assertEquals("binary", file.get("format"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void aSecondFactorIsAnUnauthorizedAnswerNotAForbiddenOne() {
        Map<String, Object> spec = (Map<String, Object>) Json.parse(SpecBuilder.build(Marlin.create(ReportsModule.class)));
        Map<String, Object> responses = responses(spec, "/reports/payouts");
        assertEquals("Not signed in, the credential is invalid, or the sign-in lacks a second factor in the last 10 minutes"
            + " (WWW-Authenticate: Bearer error=\"insufficient_user_authentication\")",
            ((Map<String, Object>) responses.get("401")).get("description"));
        assertEquals("Signed in, but without role FINANCE", ((Map<String, Object>) responses.get("403")).get("description"));
        Map<String, Object> get = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) spec.get("paths"))
            .get("/reports/payouts")).get("get");
        assertEquals("PT10M", get.get("x-second-factor"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void routesOnTheAppDefaultSaySo() {
        Map<String, Object> spec = (Map<String, Object>) Json.parse(SpecBuilder.build(Marlin.create(ProfileModule.class)));
        Map<String, Object> paths = (Map<String, Object>) spec.get("paths");
        Map<String, Object> me = (Map<String, Object>) ((Map<String, Object>) paths.get("/profile")).get("get");
        assertEquals("app default", me.get("x-marlin-access-from"));
        assertEquals("Requires: signed in (the app's default).", me.get("description"));
        assertEquals("Not signed in, or the credential is invalid",
            ((Map<String, Object>) responses(spec, "/profile").get("401")).get("description"));
        Map<String, Object> terms = (Map<String, Object>) ((Map<String, Object>) paths.get("/profile/terms")).get("get");
        assertEquals(null, terms.get("x-marlin-access-from"), "its own @Public");
    }

    @Test
    @SuppressWarnings("unchecked")
    void declaredExceptionsAreResponses() {
        Map<String, Object> spec = (Map<String, Object>) Json.parse(SpecBuilder.build(Marlin.create(ReportsModule.class)));

        Map<String, Object> latest = responses(spec, "/reports/latest");
        Map<String, Object> missing = (Map<String, Object>) latest.get("404");
        assertEquals("Report not found (ReportMissing); Not Found (ArchiveMissing)", missing.get("description"));
        assertEquals(Map.of("application/problem+json", Map.of("schema", Map.of("$ref", "#/components/schemas/Problem"))),
            missing.get("content"));

        Map<String, Object> payouts = responses(spec, "/reports/payouts");
        assertEquals(true, payouts.containsKey("404"));
        assertEquals(true, payouts.containsKey("403"), "beside the access answers");
        assertFalse(responses(spec, "/reports/dashboard").containsKey("404"));
    }

    @Test
    void aBigDecimalIsANumberOrAStringAsTheAppWritesIt() {
        assertEquals(Map.of("type", "number"), SpecBuilder.schema("java.math.BigDecimal"));
        assertEquals(Map.of("type", "string", "format", "decimal", "examples", List.of("1250.50")),
            ScopedValue.where(SpecBuilder.DECIMAL_STRINGS, true).call(() -> SpecBuilder.schema("java.math.BigDecimal")));
        assertEquals(Map.of("type", "number"),
            ScopedValue.where(SpecBuilder.DECIMAL_STRINGS, true).call(() -> SpecBuilder.schema("double")));
    }
}
