package dev.blackmarlin.flags;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.access.AccessCheck;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.spi.Feature;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Connects the app's {@link Flags} to its {@link Flag} routes as it starts, warning about routes
 * that name a flag nobody set. In dev it serves the Dev UI's Flags section and its toggles.
 */
public final class FlagsFeature implements Feature {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.flags");
    static final String DEV_HEADER = "X-Marlin-Dev";

    @Override
    public String name() {
        return "flags";
    }

    @Override
    public void install(MarlinApp app) {
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Flags> found = app.container().all().values().stream().filter(Flags.class::isInstance).filter(seen::add)
            .map(Flags.class::cast).toList();
        FlagRoutes routes = app.container().find(FlagRoutes.class).orElse(null);
        if (found.isEmpty()) {
            if (routes != null && !routes.names().isEmpty()) {
                routes.flags(); // throws, naming the fix
            }
            return;
        }
        if (found.size() > 1) {
            throw new IllegalStateException("An app has one set of flags, but " + found.size() + " Flags are provided. Keep one provider.");
        }
        Flags flags = found.getFirst();
        // Flags are asked on public routes too, where the access check hasn't signed the caller in.
        flags.connect(ctx -> AccessCheck.caller(ctx, app.authenticators(), app.accessSource()));
        if (routes != null) {
            routes.connect(flags);
            app.afterListen("flag-routes", running -> {
                for (String name : routes.names()) {
                    if (!flags.known(name)) {
                        LOG.log(System.Logger.Level.WARNING, "@Flag(\"" + name + "\") names a flag that isn't in marlin.flags or the"
                            + " marlin_flags table, so its routes answer 404. Set the flag, or check the name.");
                    }
                }
            });
        }
        if (app.config().getBoolean("marlin.dev.enabled", app.config().hasProfile("dev"))) {
            app.internalRoute(HttpMethod.GET, "/_marlin/api/flags", ctx -> ctx.json(devStatus(flags, routes)), "marlin-flags#dev-ui");
            app.internalRoute(HttpMethod.POST, "/_marlin/api/flags/toggle", ctx -> {
                if (ctx.header(DEV_HEADER).isEmpty()) {
                    throw new HttpStatusException(403, "Send the " + DEV_HEADER + " header to change flags; the Dev UI does.");
                }
                String name = ctx.query("name").orElseThrow(() -> HttpStatusException.badRequest("Name the flag: ?name=..."));
                boolean everyone = flags.rule(name, true).map(r -> !(r.enabled() && r.everyone())).orElse(true);
                ctx.json(flags.set(name, new FlagRule.Change(null, true, everyone, null, null, null, null, null)));
            }, "marlin-flags#toggle");
        }
    }

    private static Map<String, Object> devStatus(Flags flags, FlagRoutes routes) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (FlagRule r : flags.rules()) {
            Map<String, Object> flag = new LinkedHashMap<>();
            flag.put("name", r.name());
            flag.put("description", r.description());
            flag.put("source", r.source().name().toLowerCase(java.util.Locale.ROOT));
            flag.put("enabled", r.enabled());
            flag.put("everyone", r.everyone());
            flag.put("roles", List.copyOf(r.roles()));
            flag.put("tenants", List.copyOf(r.tenants()));
            flag.put("accounts", r.accounts().size());
            flag.put("percentage", r.percentage());
            flag.put("client", r.client());
            flag.put("updatedAt", r.updatedAt() == null ? null : r.updatedAt().toString());
            flag.put("updatedBy", r.updatedBy());
            out.add(flag);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("flags", out);
        List<String> missing = new ArrayList<>();
        if (routes != null) {
            for (String name : routes.names()) {
                if (!flags.known(name)) {
                    missing.add(name);
                }
            }
        }
        body.put("unknownRouteFlags", missing);
        return body;
    }
}
