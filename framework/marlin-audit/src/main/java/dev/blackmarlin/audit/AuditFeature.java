package dev.blackmarlin.audit;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.spi.Feature;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Tenants;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * {@code marlin.audit.events} (ADR 0092): keeps Marlin's security events in
 * {@code marlin_audit_log} through {@link StoredAuditEvents}. Off by default, since denied
 * requests can come in great numbers during an attack.
 *
 * <pre>{@code
 * marlin:
 *   audit:
 *     events: [account.sign-in, account.roles-changed]   # or: all
 * }</pre>
 */
public final class AuditFeature implements Feature {

    static final String EVENTS = "marlin.audit.events";
    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.audit.feature");

    @Override
    public String name() {
        return "audit";
    }

    @Override
    public void install(MarlinApp app) {
        Config config = app.config();
        List<String> listed = config.getList(EVENTS);
        if (listed.isEmpty()) {
            return;
        }
        boolean all = listed.size() == 1 && listed.getFirst().equalsIgnoreCase("all");
        if (!all && listed.stream().anyMatch(a -> a.equalsIgnoreCase("all"))) {
            throw new ConfigException(EVENTS + " lists all beside other actions (" + String.join(", ", listed)
                + "). Write `events: all` alone, or list the actions.");
        }
        Db db = app.container().find(Db.class).orElseThrow(() -> new ConfigException(EVENTS + " keeps Marlin's security"
            + " events in marlin_audit_log, but the app provides no Db. Run `marlin add postgres`, or remove " + EVENTS + "."));
        AuditLog log = app.container().find(AuditLog.class)
            .orElseGet(() -> new AuditLog(db, app.container().find(Tenants.class).orElse(null)));
        Set<String> actions = all ? Set.of() : new LinkedHashSet<>(listed);
        app.container().register(StoredAuditEvents.class, new StoredAuditEvents(db, log, actions));
        LOG.log(System.Logger.Level.INFO, "Audit events kept in marlin_audit_log: "
            + (all ? "all" : String.join(", ", listed)) + ".");
    }
}
