package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Writes to @Audited tables, with their marlin_audit_log entries in the same statement (ADR 0061). */
class AuditedTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.core.config.Config;
        import dev.blackmarlin.data.*;
        import dev.blackmarlin.data.Query;
        import java.math.BigDecimal;
        import java.util.*;
        """;

    private static final String PAYMENT = """
        @Audited(level = Audited.Level.ADVANCED)
        @Table("payments")
        public record Payment(@Id UUID id, String status, BigDecimal amount, @NotAudited String note, @Version long version) {
        }
        """;

    private static final String PAYMENTS = """
        @Repository
        public interface Payments extends CrudRepository<Payment, UUID> {
            long deleteByStatus(String status);

            @Query("update payments set status = :status where amount > :over")
            int mark(String status, BigDecimal over);

            @Query("update ledgers set closed = true")
            void closeLedgers();
        }
        """;

    private static final String MODULE = """
        @Module(providers = Payments.class)
        public final class AppModule {
            @Provides
            static Db db(Config config) {
                return Db.builder().fromConfig(config, "db").build();
            }
        }
        """;

    private static Compilation compile(String payment, String payments, String packageInfo, List<String> options) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.AppModule", IMPORTS + MODULE);
        sources.put("shop.Payment", IMPORTS + payment);
        sources.put("shop.Payments", IMPORTS + payments);
        if (packageInfo != null) {
            sources.put("shop.package-info", packageInfo + "\npackage shop;\n\nimport dev.blackmarlin.data.Audited;\n");
        }
        return Compilation.compile(sources, options);
    }

    @Test
    void everyWriteWritesItsEntryInTheSameStatement() {
        Compilation c = compile(PAYMENT, PAYMENTS, null, List.of());
        c.assertSucceeded();
        String impl = c.generatedSource("shop.Payments_Impl");
        assertTrue(impl.contains("with marlin_changed as (insert into payments"), impl);
        assertTrue(impl.contains("insert into marlin_audit_log (actor, tenant, request_id, table_name, row_id, action, changes,"
            + " reason) select ?::text, null, ?::text, 'payments', marlin_changed.id::text, 'insert'"), impl);
        assertTrue(impl.contains(", ?::text from marlin_changed"), "the reason, last of the entry's parameters: " + impl);
        assertTrue(impl.contains("dev.blackmarlin.data.Repositories.audited(insertValues(entity, true))"), impl);
        // The update reads the row before it in the same statement, locked.
        assertTrue(impl.contains("from (select to_jsonb(marlin_row) as marlin_before, marlin_row.id as marlin_id from payments"
            + " marlin_row where id = ? and version = ? for update) marlin_old"), impl);
        assertTrue(impl.contains("'status', jsonb_build_object('before', (marlin_changed.marlin_before -> 'status'), 'after',"
            + " to_jsonb(marlin_changed.status))"), impl);
        assertTrue(impl.contains("'note', to_jsonb('changed'::text)"), "@NotAudited is changed, never its values: " + impl);
        assertFalse(impl.contains("'version'"), "the version always changes, so it isn't listed: " + impl);
        // An advanced upsert locks the row, then reads it before the change.
        assertTrue(impl.contains("select 1 from payments where id = ? for update"), impl);
        assertTrue(impl.contains("dev.blackmarlin.data.Repositories.prepend(entity.id(), insertValues(entity, true))"), impl);
        assertTrue(impl.contains("case when marlin_changed.marlin_inserted then 'insert' else 'update' end"), impl);
        // Deletes, derived deletes and @Query writes to the table write an entry per row.
        assertTrue(impl.contains("with marlin_changed as (delete from payments where id = ? returning *)"), impl);
        assertTrue(impl.contains("with marlin_changed as (delete from payments where status = ? returning *)"), impl);
        assertTrue(impl.contains("with marlin_changed as (update payments set status = ? where amount > ? returning *)"), impl);
        assertTrue(impl.contains("db.update(CLOSE_LEDGERS)"), "SQL for another table runs as it is: " + impl);
        // The query builders' writes too.
        assertTrue(impl.contains("'{action}'"), impl);
    }

    @Test
    void basicEntriesHoldNoValues() {
        Compilation c = compile(PAYMENT.replace("(level = Audited.Level.ADVANCED)", ""), PAYMENTS, null, List.of());
        c.assertSucceeded();
        String impl = c.generatedSource("shop.Payments_Impl");
        assertTrue(impl.contains("marlin_changed.id::text, 'update', null, ?::text from marlin_changed"), impl);
        assertFalse(impl.contains("for update"), "a basic entry needs no before-values: " + impl);
        assertFalse(impl.contains("jsonb_build_object"), impl);
    }

    @Test
    void aPackageInfoAuditsItsTablesAndNotAuditedLeavesOneOut() {
        String plain = PAYMENT.replace("@Audited(level = Audited.Level.ADVANCED)\n", "").replace("@NotAudited ", "");
        Compilation audited = compile(plain, PAYMENTS, "@Audited", List.of());
        audited.assertSucceeded();
        assertTrue(audited.generatedSource("shop.Payments_Impl").contains("marlin_audit_log"));

        Compilation left = compile("@NotAudited\n" + plain, PAYMENTS, "@Audited", List.of());
        left.assertSucceeded();
        assertFalse(left.generatedSource("shop.Payments_Impl").contains("marlin_audit_log"));

        Compilation none = compile(plain, PAYMENTS, null, List.of());
        none.assertSucceeded();
        assertFalse(none.generatedSource("shop.Payments_Impl").contains("marlin_audit_log"), "off by default");
    }

    @Test
    void auditedAndNotAuditedTogetherFail() {
        compile("@NotAudited\n" + PAYMENT, PAYMENTS, null, List.of())
            .assertError("Payment is both @Audited and @NotAudited. Keep one.");
    }

    @Test
    void notAuditedOnATableThatIsntAuditedFails() {
        compile(PAYMENT.replace("@Audited(level = Audited.Level.ADVANCED)\n", ""), PAYMENTS, null, List.of())
            .assertError("Payment.note is @NotAudited, but Payment isn't audited, so it does nothing.",
                "Put @Audited on Payment, or remove @NotAudited.");
    }

    @Test
    void theSchemaNeedsTheAuditLog() throws Exception {
        // @Query SQL needs a sync to be checked, so these repositories have none.
        String plain = "@Repository\npublic interface Payments extends CrudRepository<Payment, UUID> {\n}";
        compile(PAYMENT, plain, null, schema(false))
            .assertError("Payment is @Audited, but db/schema.json has no table marlin_audit_log.",
                "Run `marlin add audit`, which writes its migration, then `marlin db sync`.");
        compile(PAYMENT, plain, null, schema(true)).assertSucceeded();
    }

    /** Stands in for marlin-audit on the classpath, which is how an app that ran `marlin add audit` looks. */
    private static final String AUDIT_LOG = "package dev.blackmarlin.audit;\n\npublic final class AuditLog {\n}\n";

    private static Compilation compileWithAudit(String payment, List<String> options) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.AppModule", IMPORTS + MODULE);
        sources.put("shop.Payment", IMPORTS + payment);
        sources.put("shop.Payments", IMPORTS + PAYMENTS);
        sources.put("dev.blackmarlin.audit.AuditLog", AUDIT_LOG);
        return Compilation.compile(sources, options);
    }

    @Test
    void withMarlinAuditEveryLevelIsWrittenForConfigToChoose() {
        String plain = PAYMENT.replace("@Audited(level = Audited.Level.ADVANCED)\n", "");
        Compilation c = compileWithAudit(plain, List.of());
        c.assertSucceeded();
        assertFalse(c.generatedSource("shop.Payments_Impl").contains("marlin_audit_log"), "the record's own level: none");
        String basic = c.generatedSource("shop.Payments_BasicAudit_Impl");
        assertTrue(basic.contains("marlin_changed.id::text, 'update', null, ?::text from marlin_changed"), basic);
        assertTrue(basic.contains(" * It writes basic audit entries, for when marlin.audit says so (ADR 0090)."), basic);
        assertTrue(c.generatedSource("shop.Payments_AdvancedAudit_Impl").contains("jsonb_build_object"));
        assertFalse(c.hasClass("shop.Payments_Unaudited_Impl"), "the record's own class is the unaudited one");
        String wiring = c.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains("dev.blackmarlin.data.Audits.of(c).<shop.Payments>repository(\"payments\", null,\n"
            + "                () -> new shop.Payments_Impl("), wiring);
    }

    @Test
    void anAuditedRecordKeepsItsLevelAsItsOwnClass() {
        Compilation c = compileWithAudit(PAYMENT, List.of());
        c.assertSucceeded();
        assertTrue(c.generatedSource("shop.Payments_Impl").contains("jsonb_build_object"));
        assertFalse(c.generatedSource("shop.Payments_Unaudited_Impl").contains("marlin_audit_log"));
        assertTrue(c.hasClass("shop.Payments_BasicAudit_Impl"));
        assertFalse(c.hasClass("shop.Payments_AdvancedAudit_Impl"));
        assertTrue(c.generatedSource("shop.AppModule_Wiring").contains(
            "repository(\"payments\", dev.blackmarlin.data.Audited.Level.ADVANCED,"));
    }

    @Test
    void aNotAuditedRecordIsOneClassThatConfigCantAudit() {
        String excluded = "@NotAudited\n" + PAYMENT.replace("@Audited(level = Audited.Level.ADVANCED)\n", "")
            .replace("@NotAudited String", "String");
        Compilation c = compileWithAudit(excluded, List.of());
        c.assertSucceeded();
        assertFalse(c.hasClass("shop.Payments_BasicAudit_Impl"));
        assertTrue(c.generatedSource("shop.AppModule_Wiring").contains(
            "dev.blackmarlin.data.Audits.of(c).notAudited(\"payments\", \"Payment\", new shop.Payments_Impl("));
    }

    @Test
    void withoutTheAuditLogInTheSnapshotRepositoriesStayAsTheyAre() throws Exception {
        String plain = "@Repository\npublic interface Payments extends CrudRepository<Payment, UUID> {\n}";
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.AppModule", IMPORTS + MODULE);
        sources.put("shop.Payment", IMPORTS + PAYMENT.replace("@Audited(level = Audited.Level.ADVANCED)\n", "")
            .replace("@NotAudited String", "String"));
        sources.put("shop.Payments", IMPORTS + plain);
        sources.put("dev.blackmarlin.audit.AuditLog", AUDIT_LOG);
        Compilation c = Compilation.compile(sources, schema(false));
        c.assertSucceeded();
        assertFalse(c.hasClass("shop.Payments_BasicAudit_Impl"));
        assertFalse(c.generatedSource("shop.AppModule_Wiring").contains("Audits"));
    }

    private static String column(String name, String type) {
        return """
            {"name": "%s", "type": "%s", "enum": false, "nullable": true, "default": null, "identity": false,\
             "generated": false, "comment": null}""".formatted(name, type);
    }

    /** Options pointing the build at a snapshot with the payments table, and the audit log when {@code logged}. */
    private static List<String> schema(boolean logged) throws Exception {
        Path root = Files.createTempDirectory("marlin-audit-test");
        Path migrations = Files.createDirectories(root.resolve("db/migration"));
        String migration = "create table payments (id uuid primary key);\n";
        Files.writeString(migrations.resolve("V1__payments.sql"), migration);
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
            .digest(migration.getBytes(StandardCharsets.UTF_8)));
        String payments = """
            {"schema": "public", "name": "payments", "columns": [%s, %s, %s, %s, %s], "primaryKey": ["id"], "unique": [],
             "foreignKeys": [], "indexes": []}""".formatted(column("id", "uuid"), column("status", "text"),
            column("amount", "numeric"), column("note", "text"), column("version", "bigint").replace("\"nullable\": true", "\"nullable\": false"));
        String log = """
            , {"schema": "public", "name": "marlin_audit_log", "columns": [%s], "primaryKey": ["id"], "unique": [],
             "foreignKeys": [], "indexes": []}""".formatted(column("id", "bigint"));
        Path schema = root.resolve("schema.json");
        Files.writeString(schema, """
            {"version": 1, "postgres": "17.2", "migrations": [{"file": "V1__payments.sql", "sha256": "%s"}],
             "enums": {}, "tables": [%s%s], "queries": []}
            """.formatted(sha, payments, logged ? log : ""));
        return List.of("-Amarlin.schema=" + schema, "-Amarlin.migrations=" + migrations);
    }
}
