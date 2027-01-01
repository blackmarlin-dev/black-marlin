package dev.blackmarlin.firebase;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.spi.Feature;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * In dev, serves the Dev UI's Firebase section at {@code /_marlin/api/firebase}: the project,
 * which features are on, and the last token checks and pushes with why they failed. Tokens are
 * never shown.
 */
public final class FirebaseFeature implements Feature {

    @Override
    public String name() {
        return "firebase";
    }

    @Override
    public void install(MarlinApp app) {
        List<FirebaseAuthenticator> auth = provided(app, FirebaseAuthenticator.class);
        List<AppCheck> appChecks = provided(app, AppCheck.class);
        List<LimitedUseAppCheck> limited = provided(app, LimitedUseAppCheck.class);
        List<Push> pushes = provided(app, Push.class);
        List<FirebaseAuth> admins = provided(app, FirebaseAuth.class);
        if (auth.isEmpty() && appChecks.isEmpty() && pushes.isEmpty() && admins.isEmpty()) {
            return;
        }
        if (!app.config().getBoolean("marlin.dev.enabled", app.config().hasProfile("dev"))) {
            return;
        }
        app.internalRoute(HttpMethod.GET, "/_marlin/api/firebase", ctx -> {
            Map<String, Object> status = new LinkedHashMap<>();
            status.put("projectId", app.config().get("marlin.firebase.project-id").orElse(""));
            status.put("projectNumber", app.config().get("marlin.firebase.project-number").orElse(""));
            status.put("signIn", !auth.isEmpty());
            status.put("sessionCookie", auth.stream().map(FirebaseAuthenticator::sessionCookie)
                .filter(java.util.Objects::nonNull).findFirst().orElse(""));
            status.put("emulator", auth.stream().anyMatch(FirebaseAuthenticator::emulator));
            status.put("appCheck", !appChecks.isEmpty());
            status.put("limitedUse", !limited.isEmpty());
            status.put("push", !pushes.isEmpty());
            status.put("users", !admins.isEmpty());
            status.put("checkRevoked", auth.stream().anyMatch(FirebaseAuthenticator::checksRevoked));
            List<FirebaseActivity.Check> checks = new ArrayList<>();
            auth.forEach(a -> checks.addAll(a.activity.recent()));
            appChecks.forEach(a -> checks.addAll(a.activity.recent()));
            pushes.forEach(p -> checks.addAll(p.activity.recent()));
            admins.forEach(a -> checks.addAll(a.activity.recent()));
            checks.sort(Comparator.comparing(FirebaseActivity.Check::at).reversed());
            status.put("checks", checks.stream().limit(50).map(FirebaseActivity.Check::toJson).toList());
            ctx.json(status);
        }, "marlin-firebase#dev-ui");
    }

    private static <T> List<T> provided(MarlinApp app, Class<T> type) {
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        return app.container().all().values().stream().filter(type::isInstance).filter(seen::add).map(type::cast).toList();
    }
}
