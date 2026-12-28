package dev.blackmarlin.tests.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.audit.AuditEntry;
import dev.blackmarlin.audit.AuditLog;
import dev.blackmarlin.data.Audits;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.PageRequest;
import dev.blackmarlin.data.Tenants;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.tests.data.app.DataTestModule;
import dev.blackmarlin.tests.data.app.Draft;
import dev.blackmarlin.tests.data.app.Drafts;
import dev.blackmarlin.tests.data.app.Ticket;
import dev.blackmarlin.tests.data.app.Tickets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/** marlin.audit (ADR 0090): config audits a table the code doesn't, and raises an @Audited level. */
@EnabledIf("dev.blackmarlin.tests.data.Docker#available")
@MarlinTest(value = DataTestModule.class, properties = {"marlin.audit.tables=tickets", "marlin.audit.levels.drafts=advanced"})
class AuditSettingsTest {

    @BeforeEach
    void empty(Db db) {
        db.update("delete from tickets");
        db.update("delete from drafts");
        db.update("delete from marlin_audit_log");
    }

    private static List<AuditEntry> history(Tenants tenants, AuditLog log, String table, Object id) throws Exception {
        return tenants.acrossTenants("test", () -> log.ofRow(table, id, PageRequest.of(0, 50)).items().reversed());
    }

    @Test
    void configAuditsATableWithoutAudited(Tickets tickets, Tenants tenants, AuditLog log) throws Exception {
        Ticket ticket = tickets.insert(Ticket.of("Printer jam", Ticket.State.OPEN, Ticket.Priority.URGENT));
        tickets.update(new Ticket(ticket.id(), ticket.title(), Ticket.State.CLOSED, ticket.priority()));
        tickets.deleteById(ticket.id());
        List<AuditEntry> entries = history(tenants, log, "tickets", ticket.id());
        assertEquals(List.of("insert", "update", "delete"), entries.stream().map(AuditEntry::action).toList());
        assertEquals(Map.of(), entries.get(1).changes(), "marlin.audit.level is basic by default: no values");
    }

    @Test
    void configRaisesAnAuditedLevel(Drafts drafts, Tenants tenants, AuditLog log) throws Exception {
        Draft draft = drafts.insert(Draft.of("draft"));
        drafts.update(new Draft(draft.id(), "final", null));
        List<AuditEntry> entries = history(tenants, log, "drafts", draft.id());
        assertEquals(Map.of("body", Map.of("before", "draft", "after", "final")), entries.get(1).changes(),
            "@Audited is basic; marlin.audit.levels.drafts makes it advanced");
    }

    @Test
    void theChoiceIsListedWithItsReason(Audits audits) {
        Map<String, String> tables = audits.tables();
        assertEquals("basic, marlin.audit.tables", tables.get("tickets"));
        assertEquals("advanced, marlin.audit.levels", tables.get("drafts"));
        assertEquals("advanced, @Audited", tables.get("payments"));
        assertTrue(tables.get("orders").isEmpty(), "other tables aren't audited");
    }
}
