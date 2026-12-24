package dev.blackmarlin.webhooks;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.spi.Feature;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/** In dev, serves the Dev UI's Webhooks section from the app's {@link Webhooks}. */
public final class WebhooksFeature implements Feature {

    @Override
    public String name() {
        return "webhooks";
    }

    @Override
    public void install(MarlinApp app) {
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Webhooks> found = app.container().all().values().stream().filter(Webhooks.class::isInstance).filter(seen::add)
            .map(Webhooks.class::cast).toList();
        if (found.size() != 1 || !app.config().getBoolean("marlin.dev.enabled", app.config().hasProfile("dev"))) {
            return;
        }
        Webhooks webhooks = found.getFirst();
        app.internalRoute(HttpMethod.GET, "/_marlin/api/webhooks", ctx -> ctx.json(webhooks.devStatus(50)), "marlin-webhooks#dev-ui");
    }
}
