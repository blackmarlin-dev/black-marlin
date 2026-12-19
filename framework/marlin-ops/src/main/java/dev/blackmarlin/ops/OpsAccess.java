package dev.blackmarlin.ops;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.access.AccessRule;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigChange;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.Handler;
import dev.blackmarlin.core.http.HttpStatusException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Optional;

/**
 * Who may reach the ops routes: a caller sending {@code Authorization: Bearer <marlin.ops.token>},
 * or a signed-in user holding the route's permission ({@code ops:view}, or {@code ops:act} for
 * actions such as profiles).
 */
final class OpsAccess {

    static final String VIEW = "ops:view";
    static final String ACT = "ops:act";
    private static final int MIN_TOKEN = 24;

    private final MarlinApp app;
    private volatile byte[] token;

    OpsAccess(MarlinApp app) {
        this.app = app;
        this.token = token(app.config());
        app.config().watch(List.of("marlin.ops.token"), new ConfigChange() {
            private byte[] next;

            @Override
            public void check(Config fresh) {
                next = token(fresh);
            }

            @Override
            public void apply(Config fresh) {
                token = next;
            }
        });
    }

    /** Fails startup when nobody could reach the ops routes. */
    void checkReachable() {
        if (token == null && app.container().all().values().stream().noneMatch(dev.blackmarlin.core.access.Authenticator.class::isInstance)) {
            throw new IllegalStateException("marlin.ops.enabled is true, but nobody can reach the ops routes: set marlin.ops.token"
                + " (`marlin secrets set marlin.ops.token --generate`) for Prometheus and scripts, or provide an Authenticator"
                + " (`marlin add security`) and give your operators the " + VIEW + " permission.");
        }
    }

    /** The handler, reachable with the token or the permission, never cached. */
    Handler guard(String permission, Handler handler) {
        return ctx -> {
            ctx.header("Cache-Control", "no-store");
            if (bearerMatches(ctx)) {
                handler.handle(ctx);
                return;
            }
            if (app.authenticators().isEmpty()) {
                throw new HttpStatusException(401, "Send Authorization: Bearer <marlin.ops.token> to reach the ops routes.");
            }
            app.access(AccessRule.authenticated().anyPermission(permission)).handle(ctx, () -> handler.handle(ctx));
        };
    }

    private boolean bearerMatches(Context ctx) {
        byte[] expected = token;
        if (expected == null) {
            return false;
        }
        Optional<String> header = ctx.header("Authorization");
        if (header.isEmpty() || !header.get().regionMatches(true, 0, "Bearer ", 0, 7)) {
            return false;
        }
        return MessageDigest.isEqual(expected, header.get().substring(7).strip().getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] token(Config config) {
        Optional<String> value = config.get("marlin.ops.token").map(String::strip).filter(v -> !v.isEmpty());
        if (value.isEmpty()) {
            return null;
        }
        if (value.get().length() < MIN_TOKEN) {
            throw new IllegalStateException("marlin.ops.token is " + value.get().length() + " characters; use at least " + MIN_TOKEN
                + ", such as one from `marlin secrets set marlin.ops.token --generate`.");
        }
        return value.get().getBytes(StandardCharsets.UTF_8);
    }
}
