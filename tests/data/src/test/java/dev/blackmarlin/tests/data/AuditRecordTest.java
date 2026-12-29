package dev.blackmarlin.tests.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.audit.AuditEntry;
import dev.blackmarlin.audit.AuditLog;
import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.audit.AuditContext;
import dev.blackmarlin.core.audit.AuditEvent;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.PageRequest;
import dev.blackmarlin.data.Tenants;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestResponse;
import dev.blackmarlin.testing.TestUser;
import dev.blackmarlin.tests.data.app.DataTestModule;
import dev.blackmarlin.tests.data.app.Payment;
import dev.blackmarlin.tests.data.app.Payments;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/** Entries the app writes itself, the reason, and Marlin's events kept beside them (ADR 0092). */
@EnabledIf("dev.blackmarlin.tests.data.Docker#available")
@MarlinTest(value = DataTestModule.class, properties = "marlin.audit.events=payment.checked")
class AuditRecordTest {

    @BeforeEach
    void empty(Db db) {
        db.update("delete from payments");
        db.update("delete from marlin_audit_log");
    }

    private static List<AuditEntry> all(Tenants tenants, AuditLog log) throws Exception {
        return tenants.acrossTenants("test", () -> log.between(java.time.Instant.EPOCH, java.time.Instant.now()
            .plusSeconds(60), PageRequest.of(0, 50)).items().reversed());
    }

    @Test
    void aRequestKeepsTheReasonTheEntryAndTheEvent(TestClient client, AuditLog log, Tenants tenants) throws Exception {
        TestResponse created = client.as(TestUser.of("ada").claim("tenant", "acme")).post("/payments/support",
            Map.of("status", "open", "amount", "9.99", "version", 0));
        assertEquals(201, created.status(), created.body());
        String id = String.valueOf(((Map<?, ?>) created.json()).get("id"));
        List<AuditEntry> entries = all(tenants, log);
        assertEquals(List.of("insert", "payment.approved", "payment.checked"), entries.stream().map(AuditEntry::action).toList(),
            "payment.viewed isn't listed in marlin.audit.events, so it stays in the log only");
        for (AuditEntry entry : entries) {
            assertEquals("support ticket 4411", entry.reason(), entry.action() + " carries the request's reason");
            assertEquals("ada", entry.actor());
            assertEquals("acme", entry.tenant());
            assertEquals(entries.getFirst().requestId(), entry.requestId());
            assertEquals(id, entry.rowId());
        }
        AuditEntry approved = entries.get(1);
        assertEquals("payments", approved.table());
        assertEquals(500, ((Number) approved.details().get("limit")).intValue(), "values as JSON: " + approved.details());
        assertEquals("ok", approved.outcome());
        AuditEntry checked = entries.get(2);
        assertNull(checked.table(), "an event names its target, not a table");
        assertEquals("limits", checked.details().get("rule"));
        assertEquals("POST /payments/support", checked.details().get("request"));
        assertEquals(List.of(entries.get(1)), tenants.runAs("acme", () -> log.ofAction("payment.approved",
            PageRequest.of(0, 10)).items()));
    }

    @Test
    void anEntryIsUndoneWithItsTransaction(Db db, AuditLog log, Tenants tenants) throws Exception {
        assertThrows(IllegalStateException.class, () -> db.inTransaction(() -> {
            log.record("report.exported", Map.of("rows", 12));
            throw new IllegalStateException("the export failed");
        }));
        assertEquals(List.of(), all(tenants, log), "a rolled-back export leaves no entry");
        log.record("report.exported", Map.of("rows", 12));
        AuditEntry entry = all(tenants, log).getFirst();
        assertNull(entry.table());
        assertNull(entry.actor(), "no caller outside a request");
        assertEquals(Map.of("rows", 12L), entry.details(), "JSON numbers read back as Long or BigDecimal");
    }

    @Test
    void workOutsideARequestNamesItsReason(Payments payments, AuditLog log, Tenants tenants) throws Exception {
        Payment payment = tenants.runAs("acme", () -> AuditContext.because("nightly import",
            () -> payments.insert(Payment.of("open", "1.00"))));
        tenants.runAs("acme", () -> payments.update(payment.withStatus("paid")));
        List<AuditEntry> entries = all(tenants, log);
        assertEquals("nightly import", entries.get(0).reason());
        assertNull(entries.get(1).reason(), "the reason ends with the work");
        IllegalStateException outside = assertThrows(IllegalStateException.class, () -> AuditContext.because("x"));
        assertTrue(outside.getMessage().contains("pass the work: AuditContext.because(reason, () -> ...)"), outside.getMessage());
    }

    @Test
    void anEventOutlivesTheTransactionThatRollsBack(MarlinApp app, Db db, AuditLog log, Tenants tenants) throws Exception {
        assertThrows(IllegalStateException.class, () -> db.inTransaction(() -> {
            log.record("payment.approved", "payments", "p-1", Map.of());
            app.audit().record("payment.checked", AuditEvent.Outcome.DENIED, "p-1", Map.of("rule", "limits"));
            throw new IllegalStateException("over the limit");
        }));
        List<AuditEntry> entries = all(tenants, log);
        assertEquals(List.of("payment.checked"), entries.stream().map(AuditEntry::action).toList(),
            "the denial is kept; the approval went with the transaction");
        assertEquals("denied", entries.getFirst().outcome());
    }

    @Test
    void anActionIsAreaDotVerb(AuditLog log) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> log.record("refunded", Map.of()));
        assertEquals("Audit action 'refunded' isn't area.verb. Name it as what happened to what, such as order.refunded or"
            + " report.exported; reports group entries by it.", e.getMessage());
        IllegalArgumentException noId = assertThrows(IllegalArgumentException.class,
            () -> log.record("order.refunded", "orders", null, Map.of()));
        assertTrue(noId.getMessage().contains("or call auditLog.record(\"order.refunded\", details)"), noId.getMessage());
    }
}
