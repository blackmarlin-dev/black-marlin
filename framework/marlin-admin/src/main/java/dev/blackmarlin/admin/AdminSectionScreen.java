package dev.blackmarlin.admin;

import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.http.Middleware;
import dev.blackmarlin.core.json.Json;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The routes of an {@link AdminSection}, which the generated wiring adds with
 * {@link AdminScreens#add(AdminSectionScreen, Middleware)}:
 *
 * <pre>{@code
 * GET  /admin/api/chat-reports?status=open&after=<next>
 * GET  /admin/api/chat-reports/{id}
 * POST /admin/api/chat-reports/{id}/{action}   {"reason": "Spam"}
 * }</pre>
 *
 * <p>The admin checks what staff send before the section sees it, so a section gets only filter
 * options it declared and actions the row offers now.
 */
public final class AdminSectionScreen implements AdminScreens.Screen {

    /** The most rows a section's page holds. */
    static final int MAX_SIZE = 200;

    private final String name;
    private final String label;
    private final AdminSection section;
    private AdminScreens screens;
    private Middleware access;

    /**
     * A section's screen.
     *
     * @param name    its path under {@code /admin/api}, such as {@code chat-reports}
     * @param label   its name for staff
     * @param section the rows and actions
     */
    public AdminSectionScreen(String name, String label, AdminSection section) {
        this.name = Objects.requireNonNull(name, "name");
        this.label = Objects.requireNonNull(label, "label");
        this.section = Objects.requireNonNull(section, "section");
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public String label() {
        return label;
    }

    @Override
    public Middleware access() {
        return access;
    }

    @Override
    public void added(AdminScreens screens, Middleware access) {
        if (this.screens != null) {
            throw new IllegalStateException("The admin screen " + name + " is added twice. Add it once.");
        }
        this.screens = screens;
        this.access = access;
    }

    /** {@code GET /admin/api/<name>}: one page of the section's rows. */
    public void list(Context ctx) throws Exception {
        screens.requireEnabled();
        Principal caller = Principal.current(ctx).orElse(null);
        String search = ctx.query("q").map(String::strip).orElse("");
        if (!search.isEmpty() && !section.searchable()) {
            throw HttpStatusException.badRequest(label + " has no search. Leave out ?q=.");
        }
        List<AdminScreen.Filter> filters = section.filters();
        Map<String, String> chosen = new LinkedHashMap<>();
        for (AdminScreen.Filter filter : filters) {
            String value = ctx.query(filter.name()).orElse("");
            if (value.isEmpty()) {
                if (filter.preset() != null) {
                    chosen.put(filter.name(), filter.preset());
                }
                continue;
            }
            if (!filter.options().contains(value)) {
                throw HttpStatusException.badRequest("Filter '" + filter.name() + "' can't be '" + value + "'. Use one of: "
                    + String.join(", ", filter.options()) + ".");
            }
            chosen.put(filter.name(), value);
        }
        int size = AdminScreen.size(ctx, MAX_SIZE);
        String after = ctx.query("after").filter(s -> !s.isEmpty()).orElse(null);
        List<AdminScreen.Column> columns = section.columns();
        AdminSection.Page page = section.list(new AdminSection.Query(caller, search, chosen, after, size));
        for (AdminScreen.Row row : page.rows()) {
            if (row.cells().size() != columns.size()) {
                throw new IllegalStateException(section.getClass().getSimpleName() + " gave row " + row.id() + " "
                    + row.cells().size() + " cells for " + columns.size() + " columns. Give one cell per column.");
            }
        }
        ctx.json(new AdminScreen.Listing(name, label, columns.stream()
                .map(c -> new AdminScreen.Column(c.name(), c.label(), c.kind(), false)).toList(),
            filters, section.searchable(), null, "asc", page.rows(), page.next()));
    }

    /** {@code GET /admin/api/<name>/{id}}: one row, and what staff can do to it now. */
    public void detail(Context ctx) throws Exception {
        screens.requireEnabled();
        Principal caller = Principal.current(ctx).orElse(null);
        String id = ctx.pathParam("id");
        AdminSection.Item item = section.find(caller, id)
            .orElseThrow(() -> HttpStatusException.notFound(label + " has no row with id " + id + "."));
        ctx.json(detail(id, item));
    }

    /**
     * {@code POST /admin/api/<name>/{id}/{action}}: does one of the actions the row offers now.
     * A cookie session must send its CSRF token, as for any request that changes things.
     */
    public void act(Context ctx) throws Exception {
        screens.requireEnabled();
        Principal caller = Principal.current(ctx).orElse(null);
        String id = ctx.pathParam("id");
        String name = ctx.pathParam("action");
        AdminSection.Item item = section.find(caller, id)
            .orElseThrow(() -> HttpStatusException.notFound(label + " has no row with id " + id + "."));
        AdminAction action = item.actions().stream().filter(a -> a.name().equals(name)).findFirst()
            .orElseThrow(() -> HttpStatusException.conflict(item.title() + " can't be '" + name + "' now."
                + (item.actions().isEmpty() ? " Nothing is left to do to it."
                    : " It offers: " + String.join(", ", item.actions().stream().map(AdminAction::name).toList()) + ".")));
        String reason = reason(ctx);
        if (action.reason() && reason == null) {
            throw HttpStatusException.badRequest(action.label() + " needs a reason. Send {\"reason\": \"...\"} saying why.");
        }
        if (reason != null && reason.length() > AdminAction.REASON_MAX) {
            throw HttpStatusException.badRequest("The reason is " + reason.length() + " characters; keep it to "
                + AdminAction.REASON_MAX + ".");
        }
        AdminSection.Item after = section.act(caller, id, name, reason);
        ctx.json(detail(id, after));
    }

    /** The body's {@code reason}, stripped; null without one. Read as a map, so native images need no record metadata. */
    private static String reason(Context ctx) {
        byte[] body = ctx.bodyBytes();
        if (body.length == 0) {
            return null;
        }
        Object parsed;
        try {
            parsed = Json.read(body, Object.class);
        } catch (RuntimeException e) {
            throw HttpStatusException.badRequest("The body isn't JSON. Send {\"reason\": \"...\"}, or no body.");
        }
        if (!(parsed instanceof Map<?, ?> map)) {
            throw HttpStatusException.badRequest("The body is JSON but not an object. Send {\"reason\": \"...\"}, or no body.");
        }
        Object value = map.get("reason");
        if (value != null && !(value instanceof String)) {
            throw HttpStatusException.badRequest("reason is text, such as {\"reason\": \"Spam\"}.");
        }
        String reason = value == null ? "" : ((String) value).strip();
        return reason.isEmpty() ? null : reason;
    }

    private AdminScreen.Detail detail(String id, AdminSection.Item item) {
        return new AdminScreen.Detail(name, label, id, item.title(), item.values(), item.actions());
    }

    @Override
    public String toString() {
        return "AdminSectionScreen[" + name + "]";
    }
}
