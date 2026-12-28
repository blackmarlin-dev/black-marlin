package dev.blackmarlin.tests.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.data.DataException;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Tenants;
import dev.blackmarlin.tests.data.app.DataTestModule;
import dev.blackmarlin.tests.data.app.Note;
import dev.blackmarlin.tests.data.app.Notes;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestResponse;
import dev.blackmarlin.testing.TestUser;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/** Every query of a @TenantId entity sees only the current tenant's rows. */
@EnabledIf("dev.blackmarlin.tests.data.Docker#available")
@MarlinTest(DataTestModule.class)
class TenancyTest {

    @BeforeEach
    void empty(Db db) {
        db.update("delete from notes");
    }

    @Test
    void tenantsSeeOnlyTheirRows(Notes notes, Tenants tenants) throws Exception {
        Note a = tenants.runAs("acme", () -> notes.insert(Note.titled("plan")));
        tenants.runAs("globex", () -> notes.insertAll(List.of(Note.titled("plan"), Note.titled("budget"))));
        assertEquals("acme", a.tenantId(), "the tenant comes from the scope");

        assertEquals(1L, tenants.runAs("acme", notes::count));
        assertEquals(2L, tenants.runAs("globex", notes::count));
        assertEquals(1, tenants.runAs("acme", () -> notes.findByTitle("plan")).size());
        assertEquals(List.of("budget", "plan"), tenants.runAs("globex", notes::mine).stream().map(Note::title).toList());
        assertEquals(List.of("plan"), tenants.runAs("acme", () -> notes.either("plan", "budget")).stream()
            .map(Note::title).toList(), "an OR in the condition can't escape the tenant filter");
        assertEquals(List.of("plan"), tenants.runAs("acme", () -> notes.createQueryBuilder("note")
            .where("note.title = :plan", Map.of("plan", "plan"))
            .orWhere("note.title = :budget", Map.of("budget", "budget"))
            .getMany()).stream().map(Note::title).toList(), "nor can createQueryBuilder's orWhere");

        assertEquals(java.util.Optional.empty(), tenants.runAs("globex", () -> notes.findById(a.id())));
        assertEquals(false, tenants.runAs("globex", () -> notes.deleteById(a.id())));
        assertEquals(404, assertThrows(HttpStatusException.class,
            () -> tenants.runAs("globex", () -> notes.update(new Note(a.id(), null, "stolen")))).status());
        assertEquals(409, assertThrows(HttpStatusException.class,
            () -> tenants.runAs("globex", () -> notes.upsert(new Note(a.id(), null, "stolen")))).status());
        assertEquals("plan", tenants.runAs("acme", () -> notes.getById(a.id())).title());
    }

    @Test
    void writingAnotherTenantsRowFails(Notes notes, Tenants tenants) {
        HttpStatusException e = assertThrows(HttpStatusException.class,
            () -> tenants.runAs("acme", () -> notes.insert(new Note(null, "globex", "sneaky"))));
        assertEquals(403, e.status());
        assertTrue(e.getMessage().contains("Can't write a Note of tenant globex while working for tenant acme. Leave tenantId"
            + " empty"), e.getMessage());
    }

    @Test
    void acrossTenantsSeesEverything(Notes notes, Tenants tenants) throws Exception {
        tenants.runAs("acme", () -> notes.insert(Note.titled("one")));
        tenants.runAs("globex", () -> notes.insert(Note.titled("two")));
        assertEquals(2L, tenants.acrossTenants("test report", notes::count));
        assertEquals(2L, tenants.acrossTenants("test report", notes::everywhere));
        Note explicit = tenants.acrossTenants("backfill", () -> notes.insert(new Note(null, "initech", "three")));
        assertEquals("initech", explicit.tenantId());

        DataException outside = assertThrows(DataException.class, () -> tenants.runAs("acme", notes::everywhere));
        assertTrue(outside.getMessage().contains("works on every tenant: call it inside tenants.acrossTenants"),
            outside.getMessage());
        DataException noTenant = assertThrows(DataException.class,
            () -> tenants.acrossTenants("backfill", () -> notes.insert(Note.titled("orphan"))));
        assertTrue(noTenant.getMessage().contains("Set Note.tenantId when writing inside tenants.acrossTenants"),
            noTenant.getMessage());
    }

    @Test
    void outsideARequestTheTenantMustBeNamed(Notes notes) {
        DataException e = assertThrows(DataException.class, notes::findAll);
        assertTrue(e.getMessage().contains("tenants.runAs(tenantId"), e.getMessage());
    }

    @Test
    void requestsUseTheCallersTenantClaim(TestClient client) {
        TestClient acme = client.as(TestUser.of("ada").claim("tenant", "acme"));
        TestClient globex = client.as(TestUser.of("bob").claim("tenant", "globex"));
        TestResponse created = acme.post("/notes", Map.of("title", "roadmap"));
        assertEquals(201, created.status(), created.body());
        assertEquals("acme", created.json(Map.class).get("tenantId"));
        globex.post("/notes", Map.of("title", "secret"));

        assertEquals(List.of("roadmap"), titles(acme.get("/notes")));
        assertEquals(List.of("secret"), titles(globex.get("/notes")));

        TestResponse forged = acme.post("/notes", Map.of("title", "x", "tenantId", "globex"));
        assertEquals(403, forged.status(), forged.body());

        TestResponse none = client.as(TestUser.of("cy")).get("/notes");
        assertEquals(403, none.status(), none.body());
        assertTrue(none.body().contains("no tenant"), none.body());
    }

    private static List<Object> titles(TestResponse response) {
        assertEquals(200, response.status(), response.body());
        List<?> notes = response.json(List.class);
        return notes.stream().map(n -> (Object) ((Map<?, ?>) n).get("title")).toList();
    }
}
