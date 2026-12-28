package dev.blackmarlin.tests.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.audit.AuditEntry;
import dev.blackmarlin.audit.AuditLog;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.PageRequest;
import dev.blackmarlin.data.Tenants;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestResponse;
import dev.blackmarlin.testing.TestUser;
import dev.blackmarlin.tests.data.app.DataTestModule;
import dev.blackmarlin.tests.data.app.Draft;
import dev.blackmarlin.tests.data.app.Draft_;
import dev.blackmarlin.tests.data.app.Drafts;
import dev.blackmarlin.tests.data.app.Payment;
import dev.blackmarlin.tests.data.app.Payment_;
import dev.blackmarlin.tests.data.app.Payments;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/** @Audited tables: every write leaves its marlin_audit_log entry, in the same statement (ADR 0061). */
@EnabledIf("dev.blackmarlin.tests.data.Docker#available")
@MarlinTest(DataTestModule.class)
class AuditedTest {

    @BeforeEach
    void empty(Db db) {
        db.update("delete from payments");
        db.update("delete from drafts");
        db.update("delete from marlin_audit_log");
    }

    private Tenants tenants;

    @BeforeEach
    void tenants(Tenants tenants) {
        this.tenants = tenants;
    }

    /** The row's entries, oldest first; read across tenants, as an admin's report would. */
    private List<AuditEntry> history(AuditLog log, String table, Object id) throws Exception {
        return tenants.acrossTenants("test", () -> log.ofRow(table, id, PageRequest.of(0, 50)).items().reversed());
    }

    @Test
    void advancedEntriesHoldTheValuesBeforeAndAfter(Payments payments, Tenants tenants, AuditLog log) throws Exception {
        Payment paid = tenants.runAs("acme", () -> {
            Payment created = payments.insert(Payment.of("open", "1250.50"));
            Payment updated = payments.update(created.withStatus("paid"));
            return payments.update(updated);
        });
        List<AuditEntry> entries = history(log, "payments", paid.id());
        assertEquals(List.of("insert", "update", "update"), entries.stream().map(AuditEntry::action).toList());
        AuditEntry insert = entries.getFirst();
        assertEquals("acme", insert.tenant(), "the row's tenant");
        assertNull(insert.actor(), "no caller outside a request");
        assertNotNull(insert.at());
        assertEquals("ok", insert.outcome());
        assertEquals(Map.of("after", "open"), insert.changes().get("status"));
        assertEquals(Map.of("after", new BigDecimal("1250.50")), insert.changes().get("amount"), "numeric keeps its scale");
        assertEquals("changed", insert.changes().get("card"), "@Encrypt values never reach the log");
        assertEquals("changed", insert.changes().get("note"), "nor @NotAudited ones");
        // An @Encrypt column without a blind index is encrypted afresh on every write, so it's listed whenever written.
        assertEquals(Map.of("status", Map.of("before", "open", "after", "paid"), "card", "changed"), entries.get(1).changes(),
            "only what changed; the version isn't listed");
        assertEquals(Map.of("card", "changed"), entries.get(2).changes(), "an update that changes nothing still leaves an entry");
    }

    @Test
    void aStaleUpdateLeavesNoEntry(Payments payments, Tenants tenants, AuditLog log) throws Exception {
        Payment created = tenants.runAs("acme", () -> payments.insert(Payment.of("open", "10.00")));
        tenants.runAs("acme", () -> payments.update(created.withStatus("paid")));
        assertEquals(409, assertThrows(HttpStatusException.class,
            () -> tenants.runAs("acme", () -> payments.update(created.withStatus("void")))).status());
        assertEquals(2, history(log, "payments", created.id()).size());
    }

    @Test
    void upsertsSayWhichTheyDid(Payments payments, Tenants tenants, AuditLog log) throws Exception {
        UUID id = UUID.randomUUID();
        Payment first = new Payment(id, null, "open", new BigDecimal("5.00"), null, null, 0);
        tenants.runAs("acme", () -> payments.upsert(first));
        tenants.runAs("acme", () -> payments.upsert(first.withStatus("paid")));
        List<AuditEntry> entries = history(log, "payments", id);
        assertEquals(List.of("insert", "update"), entries.stream().map(AuditEntry::action).toList());
        assertEquals(Map.of("before", "open", "after", "paid"), entries.get(1).changes().get("status"));
    }

    @Test
    void deletesAndQueryWritesLeaveAnEntryPerRow(Payments payments, Tenants tenants, AuditLog log) throws Exception {
        List<Payment> rows = tenants.runAs("acme", () -> payments.insertAll(List.of(Payment.of("open", "1.00"),
            Payment.of("open", "200.00"), Payment.of("void", "3.00"))));
        assertEquals(1, tenants.runAs("acme", () -> payments.markOver(new BigDecimal("100"), "review")));
        assertEquals(1L, tenants.runAs("acme", () -> payments.deleteByStatus("void")));
        assertTrue(tenants.runAs("acme", () -> payments.deleteById(rows.getFirst().id())));
        assertEquals(1L, tenants.runAs("acme", () -> payments.update().set(Payment_.status, "held")
            .where(Payment_.status.eq("review")).execute()));

        assertEquals(List.of("insert", "delete"), history(log, "payments", rows.getFirst().id()).stream()
            .map(AuditEntry::action).toList());
        assertEquals(Map.of("before", "open"), history(log, "payments", rows.getFirst().id()).get(1).changes().get("status"));
        assertEquals(List.of("insert", "update", "update"), history(log, "payments", rows.get(1).id()).stream()
            .map(AuditEntry::action).toList(), "the @Query write and the update() builder");
        assertEquals(List.of("insert", "delete"), history(log, "payments", rows.get(2).id()).stream()
            .map(AuditEntry::action).toList());
    }

    @Test
    void aRequestRecordsWhoAndWhichRequest(TestClient client, AuditLog log, Tenants tenants) throws Exception {
        TestResponse created = client.as(TestUser.of("ada").claim("tenant", "acme")).post("/payments",
            Map.of("status", "open", "amount", "9.99", "version", 0));
        assertEquals(201, created.status(), created.body());
        String id = String.valueOf(((Map<?, ?>) created.json()).get("id"));
        AuditEntry entry = tenants.runAs("acme", () -> log.ofRow("payments", id, PageRequest.of(0, 1)).items().getFirst());
        assertEquals("ada", entry.actor());
        assertNotNull(entry.requestId());
        assertEquals(List.of(entry), tenants.runAs("acme", () -> log.ofRequest(entry.requestId())));
        assertEquals(1, tenants.runAs("acme", () -> log.byActor("ada", PageRequest.of(0, 10)).total()));
        assertEquals(0, tenants.runAs("globex", () -> log.byActor("ada", PageRequest.of(0, 10)).total()),
            "another tenant's entries stay out of its reads");
        assertEquals(1, tenants.runAs("acme", () -> log.between(entry.at().minusSeconds(1), Instant.now().plusSeconds(60),
            PageRequest.of(0, 10)).total()));
        assertThrows(dev.blackmarlin.data.DataException.class, () -> log.byActor("ada", PageRequest.of(0, 10)),
            "outside a request, a tenant app names the tenant, as for its repositories");
    }

    @Test
    void basicEntriesCoverSoftDeletesRestoresAndPurges(Drafts drafts, AuditLog log) throws Exception {
        Draft draft = drafts.insert(Draft.of("draft"));
        drafts.update(new Draft(draft.id(), "final", null));
        drafts.deleteById(draft.id());
        drafts.restoreById(draft.id());
        drafts.select().where(Draft_.body.eq("final")).delete();
        drafts.purgeById(draft.id());
        List<AuditEntry> entries = history(log, "drafts", draft.id());
        assertEquals(List.of("insert", "update", "delete", "restore", "delete", "delete"),
            entries.stream().map(AuditEntry::action).toList());
        assertEquals(Map.of(), entries.get(1).changes(), "basic entries hold no values");
    }
}
