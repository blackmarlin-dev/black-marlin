package dev.blackmarlin.admin;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.access.AccessCheck;
import dev.blackmarlin.core.access.AccessRule;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.http.Middleware;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The app's admin screens (ADR 0098), one per {@code @Admin} class. The generated wiring adds
 * each screen with its access check and serves its routes; the first one added also serves the
 * page at {@code /admin} and the list of screens at {@code /admin/api}.
 *
 * <p>Off until {@code marlin.admin.enabled: true}: every admin route answers 404 until then. The
 * page signs staff in with the app's session cookie, at {@code marlin.admin.sign-in}
 * ({@code /auth/session}, which {@code marlin add accounts} writes, by default).
 */
public final class AdminScreens {

    /** The list of screens the caller may open, for the page's navigation. */
    public record Index(String title, String user, List<Entry> screens) {
    }

    /** One screen in the index. */
    public record Entry(String name, String label) {
    }

    /** A screen of the admin: an entity's, or a section's whose rows come from code. */
    public sealed interface Screen permits AdminScreen, AdminSectionScreen {

        /** Its path under {@code /admin/api}. */
        String name();

        /** Its name for staff. */
        String label();

        /** The access check of its routes, set when it's added. */
        Middleware access();

        /** Called once, by {@link AdminScreens#add}. */
        void added(AdminScreens screens, Middleware access);
    }

    private final boolean enabled;
    private final String title;
    private final String signIn;
    private final List<Screen> screens = new CopyOnWriteArrayList<>();

    private AdminScreens(Config config) {
        this.enabled = config.getBoolean("marlin.admin.enabled", false);
        this.title = config.getString("app.name", "App");
        this.signIn = config.getString("marlin.admin.sign-in", "/auth/session");
        if (!signIn.startsWith("/")) {
            throw new IllegalStateException("marlin.admin.sign-in is '" + signIn + "', but it's a path on this app, such as"
                + " /auth/session. Set it to the route that starts a session cookie.");
        }
    }

    /** The app's screens, created with the page and index routes the first time it's asked for. */
    public static AdminScreens of(MarlinApp app) {
        return app.container().shared(AdminScreens.class, () -> {
            AdminScreens screens = new AdminScreens(app.config());
            app.route(HttpMethod.GET, "/admin", List.of(), screens::page, AdminScreens.class.getName() + "#page");
            app.route(HttpMethod.GET, "/admin/api", List.of(app.access(AccessRule.authenticated())), screens::index,
                AdminScreens.class.getName() + "#index");
            return screens;
        });
    }

    /**
     * Adds an entity's screen, whose routes check {@code access}.
     *
     * @return the screen, for its routes
     */
    public <E, ID> AdminScreen<E, ID> add(AdminScreen<E, ID> screen, Middleware access) {
        register(screen, access);
        return screen;
    }

    /**
     * Adds a section's screen, whose routes check {@code access}.
     *
     * @return the screen, for its routes
     */
    public AdminSectionScreen add(AdminSectionScreen screen, Middleware access) {
        register(screen, access);
        return screen;
    }

    private void register(Screen screen, Middleware access) {
        for (Screen other : screens) {
            if (other.name().equals(screen.name())) {
                throw new IllegalStateException("Two admin classes show " + screen.name() + ". Keep one @Admin class per"
                    + " entity, and give sections names no table has.");
            }
        }
        screen.added(this, access);
        screens.add(screen);
    }

    /** The screens added so far, in order. */
    public List<Screen> screens() {
        return List.copyOf(screens);
    }

    /** Whether {@code marlin.admin.enabled} is true. */
    public boolean enabled() {
        return enabled;
    }

    void requireEnabled() {
        if (!enabled) {
            throw HttpStatusException.notFound("The admin is off. Set marlin.admin.enabled: true to turn it on.");
        }
    }

    private void page(Context ctx) {
        if (!enabled) {
            ctx.status(404).text("The admin is off. Set marlin.admin.enabled: true to turn it on.");
            return;
        }
        // The page holds no data: it asks /admin/api for what the caller may see.
        ctx.header("Content-Security-Policy", "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline';"
            + " connect-src 'self'; img-src 'self' data:; form-action 'self'; frame-ancestors 'none'; base-uri 'none'");
        ctx.header("Cache-Control", "no-store");
        ctx.html(AdminPage.html(title, signIn));
    }

    private void index(Context ctx) throws Exception {
        requireEnabled();
        Principal caller = Principal.current(ctx).orElse(null);
        List<Entry> open = new ArrayList<>();
        for (Screen screen : screens) {
            if (allows(screen, caller)) {
                open.add(new Entry(screen.name(), screen.label()));
            }
        }
        ctx.json(new Index(title, caller == null ? null : caller.subject(), open));
    }

    /** Whether {@code caller} may open {@code screen}, for the index. */
    private static boolean allows(Screen screen, Principal caller) throws Exception {
        return screen.access() instanceof AccessCheck check ? check.allows(caller) : caller != null;
    }

    @Override
    public String toString() {
        return "AdminScreens" + Map.of("enabled", enabled, "screens", screens.stream().map(Screen::name).toList());
    }
}
