package {{basePkg}}.audit;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.audit.AuditLog;
import dev.blackmarlin.data.Db;
{{dbModuleImport}}
/**
 * Audit logs on data (ADR 0061): put @Audited on a @Table record, or on a package-info.java for
 * every table under it, and each change is recorded in marlin_audit_log in the same statement.
 * Inject AuditLog to read a row's history, a caller's changes or a time range, and to record
 * entries of your own, such as auditLog.record("order.refunded", "orders", id, details) (ADR
 * 0092). Added by `marlin add audit`.
 */
@Module(imports = {{dbModule}}.class, exports = AuditLog.class)
public final class AuditModule {

    /** With tenancy, take Tenants too, new AuditLog(db, tenants), so a tenant reads only its own entries. */
    @Provides
    static AuditLog auditLog(Db db) {
        return new AuditLog(db);
    }
}
