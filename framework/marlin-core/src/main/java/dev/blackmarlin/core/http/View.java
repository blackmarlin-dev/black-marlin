package dev.blackmarlin.core.http;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * A page rendered from a template: return one from a route to answer with HTML.
 *
 * <pre>{@code
 * @Get("/orders")
 * public View list() {
 *     return View.of("orders/list").with("orders", orders.findAll());
 * }
 * }</pre>
 *
 * <p>The template engine is the provided {@link dev.blackmarlin.core.spi.ViewRenderer}, such as
 * marlin-template's {@code Templates}; add one with {@code marlin add template}. The model holds
 * the values given here, plus the app's {@link dev.blackmarlin.core.spi.ViewGlobals}, such as
 * {@code csrfToken} with cookie sessions.
 */
public final class View {

    private final String template;
    private final Map<String, Object> model = new LinkedHashMap<>();
    private int status;

    private View(String template) {
        Objects.requireNonNull(template, "template");
        if (template.isBlank() || template.startsWith("/") || template.contains("..")) {
            throw new IllegalArgumentException("A template name is a path under the templates folder without its extension,"
                + " such as orders/list, not '" + template + "'.");
        }
        this.template = template;
    }

    /**
     * The template {@code template}, such as {@code orders/list} for {@code orders/list.jte}.
     *
     * @param template the template's path without its extension
     * @return the view, with an empty model
     */
    public static View of(String template) {
        return new View(template);
    }

    /**
     * The template {@code template} with {@code model}.
     *
     * @param template the template's path without its extension
     * @param model    the values the template reads, by name
     * @return the view
     */
    public static View of(String template, Map<String, ?> model) {
        View view = new View(template);
        model.forEach(view::with);
        return view;
    }

    /**
     * Adds a value the template reads as {@code name}.
     *
     * @return this view
     */
    public View with(String name, Object value) {
        model.put(Objects.requireNonNull(name, "name"), value);
        return this;
    }

    /**
     * Answers with {@code status} instead of the route's, such as 422 for a form shown again
     * with its errors.
     *
     * @return this view
     */
    public View status(int status) {
        if (status < 100 || status > 599) {
            throw new IllegalArgumentException("An HTTP status is between 100 and 599, not " + status + ".");
        }
        this.status = status;
        return this;
    }

    /** The template's path without its extension. */
    public String template() {
        return template;
    }

    /** The values given with {@link #with}. */
    public Map<String, Object> model() {
        return Collections.unmodifiableMap(model);
    }

    /** The status set with {@link #status(int)}, or 0 for the route's. */
    public int statusCode() {
        return status;
    }

    @Override
    public String toString() {
        return "View[" + template + "]";
    }
}
